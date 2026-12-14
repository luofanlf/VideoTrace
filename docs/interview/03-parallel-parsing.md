# 03 并行解析、时间轴证据与章节报告

> **电梯陈述（30 秒）**：一个视频读一次、探测一次，然后语音和画面两路并行：语音按 120 秒窗提 16 kHz WAV、再按 30 秒分段做 ASR；画面按镜头变化抽帧、每窗最多 12 张、每 4 张一批做 OCR。两路都产出带**原视频时间**的证据（F/O/T 编号），汇合后按时间组织成时间轴。发布有两条路径：legacy 报告按 120 秒窗一章，Writer 写、服务端校验证据编号、Critic 审、最多修订一次；timeline（问答用）把时间轴按 300 秒/6000 字符分批摘要，再合并成 3–15 章大纲，并写索引作业。两条都在同一个事务里发布。

对应简历条目：

> 并行解析：使用 CompletableFuture 并行执行 ASR 与关键帧 OCR，按原视频时间生成 start/end + src timeline，支撑引用回查。

---

## 1. 链路

```
ParseWorker → VideoParser.parse(taskId, generation, objectKey)
  ├─ 临时目录 + 从 MinIO 下载源文件（一次）
  ├─ ffprobe：时长、视频/音频轨道、起始偏移（-copyts 下的原片时钟）
  ├─ VideoWindow.plan(duration, 120s)：连续半开区间，末窗截止到真实时长
  ├─ ParseBranches.combine(audio, vision, merge)
  │    ├─ 信号量：同时最多 2 个视频
  │    ├─ supplyAsync(audio)  ─┐
  │    ├─ supplyAsync(vision) ─┤ 专用线程池 4 线程，有界队列 4
  │    └─ thenCombine         ←┘ 等两路都结束（含异常）
  ├─ merge → VideoParser.Timeline(duration, hasAudio, frames, segments, context)
  └─ finally：删除临时目录；失败/未发布时删除已上传帧
       │
       ├─ 共同：TimelineAssembler.assemble(...) → List<TimelineEntry>（seq + 时间 + src）
       │
       ├─ timeline 路径（问答用）
       │    └─ OutlineGenerator.generate：300 s / 6000 字符分批摘要 → 合并成 3–15 章
       │         └─ 发布：timeline + chapters + evidence + parse_index_job（同一事务）
       │
       └─ legacy 路径（章节报告）
            ├─ 每 120 s 窗：DeepSeekReports.chapter → Writer / Critic / 修订
            └─ 每 12 章归并一次概览 → 发布：timeline 快照 + chapters + sections
```

### 1.1 两路各自做什么

| | 语音支路 | 视觉支路 |
| --- | --- | --- |
| 输入 | 原片音轨 | 原片视频轨 |
| FFmpeg | `atrim` + `asetpts` + `aresample=16000`，单声道 PCM | `trim` + `select='eq(n,0)+gt(scene,0.4)*gte(t-prev_selected_t,2)'`，缩放 640×360 |
| 调用 | DeepSeek ASR，每 30 秒一段 | DeepSeek OCR，每批最多 4 张 |
| 产出 | `Segment(start, end, text)` | `Still(time, path)` → `ScreenText(time, text)` |
| 时间 | 段内偏移 + 窗起点，再 clamp 到窗尾 | 从 FFmpeg `metadata=mode=print` 的 `pts:` 解析原始时间 |
| 空结果 | 无音轨 → 跳过 ASR，`hasAudio=false` | 无文字 → 该帧没有 OCR 条目（但仍有 FRAME） |

**关键点：两路都不改时间轴。** FFmpeg 用 `-copyts -start_at_zero` 保留原始 PTS，Java 只做「窗起点 + 段内偏移」的换算；画面时间直接取 metadata 里的 pts 微秒数。所以最终引用能精确跳回原片。

### 1.2 并行的边界在哪

```java
videos.acquire();                       // 一个视频一个许可，最多 2 个视频
var speech = submit(audio);
var frames = submit(vision);
return speech.thenCombine(frames, merge).join();   // 两路都结束才返回
```

- **为什么先 `acquire` 再提交两路**：如果按「每个分支各拿一个许可」，两个视频可能各拿到一个分支许可，互相卡住；按视频整对获取，保证每个获准的视频都有 2 个线程可用。
- **为什么 `thenCombine` 能保证「另一支结束后才清理」**：`BiRelay` 要两个输入都有结果才完成（即使其中一个是异常），所以 `join()` 抛错时另一支已经结束，临时目录可以安全删除。
- **异常传播**：`CompletionException` 的 cause 是 `Exception`/`Error` 就原样抛出，让 `ParseWorker` 区分「媒体问题」和「系统问题」。
- **拒绝策略**：线程池有界队列 + 关闭时 `RejectedExecutionException` 转成 failed future，避免关停时 hang 住。

### 1.3 合并成时间轴

`VideoContext.from()` 先给每个证据编号：

| 编号 | 来源 | 时间 | 含义 |
| --- | --- | --- | --- |
| `F0`, `F1`… | FRAME | 某一瞬间 | 可回看的原帧 |
| `O0`, `O1`… | OCR | 与帧同一瞬间 | 画面上的字 |
| `T0`, `T1`… | ASR | `[start, end)` | 一段语音 |

然后 `TimelineAssembler` 把它们压成「行」：

1. 每条 ASR 自成一行（30 秒一段）。
2. 画面/OCR 如果落在某条 ASR 行的时间区间内，就**挂到那一行**（同一行可能同时有语音和画面）。
3. 否则按 10 秒桶（`timelineWindow`）建视觉行，起点取「上一条 ASR 的结束」和「桶起点」的较大者，终点取「下一条 ASR 的起点」和「桶终点」的较小者——保证行与行不重叠、且覆盖全片。
4. 按 start 排序，`seq` 从 0 开始编号，文本用 `\n` 连接，`src` 记录来源列表。

```json
{"seq": 17, "startSeconds": 510.0, "endSeconds": 540.0,
 "text": "接下来看注意力机制的公式\n[屏幕] Q K^T / sqrt(d)",
 "src": [{"type":"ASR","id":"T17"},{"type":"FRAME","id":"F41","frameIndex":41},
         {"type":"OCR","id":"O41","frameIndex":41}]}
```

**为什么行是「30 秒级」而不是逐句**：ASR 返回的是一段文本，没有词级时间戳；强行按标点切分会产生假精度。行级时间 = 证据的真实粒度，引用时不会假装精确到秒。

### 1.4 发布的两条路径：章节报告 vs 时间轴大纲

两条路径共用同一批证据，但产物和成本不同。**问答和检索走 timeline；legacy 是带审阅的章节报告，不写 `parse_timeline`、也不建索引，所以 legacy 任务不能问答。**

#### A. legacy：每 120 秒窗一章，Writer → 校验 → Critic

```
material(window)：
  取与本窗相交的证据 → 按来源限额抽样（FRAME 12 / OCR 24 / ASR 160）
  每条文字截前 512 字符；帧以 JPEG 附在消息里（≤512 KiB/张）
  prompt 里给每条证据编号 + 时间 + 来源
Writer：返回 {title, summary, sections:[{text, evidenceId}]}
  → decodeChapter：evidenceId 必须在本窗素材内，否则直接失败
Critic：拿「同一批素材 + 候选 JSON」判断 approved/feedback
  → 拒绝则带反馈重写一次；再拒 → 整任务失败
Overview：每 12 章归并一组摘要，逐层归并到全片概览
```

这里有两个「不信任模型」的点：
- **引用编号由程序校验**：模型只能引用本窗实际给过的 F/O/T，编号换算出时间由 DB 里的证据决定，不由模型输出。
- **Critic 不是二次生成**：它只判断「这条主张有没有被这份材料支持」，避免 Writer 和 Critic 一起编。

成本：17 个窗 ×（写 + 审）= 34 次调用，加一次修订最多 68 次，再加 2 次概览。

#### B. timeline：分批摘要 → 合并大纲 → 建索引

```
OutlineGenerator.batches(rows, 300 s, 6000 字符)
  → 每批：【batch 摘要（≤600 字）+ 3–6 个关键词】（一次模型调用，step=outline-b-N）
  → 合并：【把相邻批次并成 target 章】（target = min(批次数, clamp(round(duration/600), 3, 15))，短于 10 分钟为 1 章）
  → 解析校验：firstBatch 必须连续、lastBatch 必须接上、最后覆盖全部批次
  → 失败：带 -repair 检查点重试一次；仍失败则按批次均分自动分段（不中断任务）
  → 发布：parse_timeline 行 + parse_chapter（无 sections）+ parse_index_job
```

**为什么 timeline 不逐章审**：它的产物是「可检索的行 + 粗粒度大纲」，事实由行级证据和引用校验兜底；逐章 Writer/Critic 会让一次解析的调用数翻几倍。需要「带审阅的详细章节」时用 legacy。

**两条路径的共同点**：都只发布一次（单事务）、都受 `generation` 栅栏保护、都用同一批 F/O/T 证据。

---

## 2. 数据流转

| 阶段 | 数据结构 | 时间语义 | 去向 |
| --- | --- | --- | --- |
| ffprobe | `Tracks(duration, videoIndex, videoStart, audioIndex, audioStart)` | 容器时长、轨道起始偏移 | 窗口规划、音频起点 |
| 抽帧 | `Still(timeSeconds, Path)` | FFmpeg 原始 PTS | OCR + 上传 MinIO |
| OCR | `ScreenText(timeSeconds, text)` | 与帧同一瞬间 | 证据 |
| ASR | `Segment(start, end, text)` | 窗内偏移 + 窗起点 | 证据 |
| 证据 | `Evidence(id, source, start, end, frameIndex, text)` | 原片秒 | 章节素材、时间轴 |
| 时间轴 | `TimelineEntry(seq, start, end, text, src)` | 原片秒 | 检索、引用 |
| 章节 | `VideoChapter(index, start, end, title, summary, sections, keywords)` | 连续半开区间 | 发布、路由 |
| 帧对象 | `parse-frames/{taskId}/{generation}/{index}.jpg` | — | 前端 `<img>`、Agent 读图 |

### 2.1 一个 32 分钟视频的规模

| 项 | 估算 | 说明 |
| --- | --- | --- |
| 窗口 | 17 个（120 s） | 末窗 48 秒 |
| 帧 | ≤ 204 张 | 每窗 12 张上限，实际由切镜决定 |
| ASR 段 | ≤ 66 段（30 s） | 有音轨时 |
| legacy 章节调用 | 17 ×（写 + 审）≈ 34 次 | 加一次修订最多 68 次 |
| timeline 大纲调用 | 约 7 批 + 1 次合并 ≈ 8 次 | 300 s/批，末批可短 |
| 临时磁盘 | 源片大小 + WAV + JPEG | 源片是完整下载，2 GiB 视频需要 2 GiB 临时空间 |

---

## 3. 技术选型与思考

| 决策点 | 选择 | 备选 | 为什么 | 代价 |
| --- | --- | --- | --- | --- |
| 并发模型 | `CompletableFuture` + 专用线程池 | `@Async`、虚拟线程、消息拆分 | 两路是「同一任务内的依赖」，不是独立任务；需要精确控制池大小和汇合点 | 手写异常/清理逻辑 |
| 线程池大小 | `workers × 2 = 4` | 无界、CPU×2 | 每个视频占 2 个线程；有界队列防止任务堆积 | 超过 2 个视频要等 |
| 视频级限流 | `Semaphore(2, fair)` | 线程池直接限 | 保证「一个视频的两路」同时进入，避免半进半等 | 公平锁有轻微开销 |
| 抽帧策略 | 首帧 + 场景变化 + 最小间隔 | 固定 fps 抽帧 | 切镜处信息量最大；固定 fps 会重复/浪费 | 静止长镜头可能只留首帧 |
| OCR 批次 | 4 张/请求 | 1 张、全部 | 4 张在延迟和上下文之间平衡；单张太贵，全片一次超限 | 一帧失败会拖累整批 |
| ASR 分段 | 30 s | 整窗 120 s、词级 | 接口按段返回，30 s 与供应商上限/延迟匹配 | 时间精度只到段 |
| 报告粒度 | legacy 每窗一章；timeline 按批次合并 3–15 章 | 全片一次、固定字数切分 | 窗口边界与证据边界一致，引用可回查 | legacy 调用多；timeline 章粗 |
| 质量控制 | legacy：Writer + 程序校验 + Critic；timeline：程序校验 + 引用校验 | 只 Writer、只 Critic | 程序保证「引用存在」，Critic 保证「语义支持」 | legacy 成本约 2 倍 |

### 3.1 为什么不用虚拟线程做这两路

虚拟线程适合「大量阻塞 IO」，但这里真正的瓶颈是 **FFmpeg 子进程和模型 QPS**，不是线程数。FFmpeg 每个进程吃 CPU，模型有令牌桶，起 100 个虚拟线程只会让它们排队。固定 4 个平台线程 + 信号量反而让资源边界清晰、可观测。

（Agent 的模型调用用了虚拟线程，因为那里是「等 HTTP 响应」，且需要按 deadline 取消——场景不同。）

### 3.2 为什么「一个视频读一次、两路各自解码」

两路都从同一个本地文件读，FFmpeg 各自 seek。好处是两路完全独立，任一路可以先开始；坏处是两个 FFmpeg 进程竞争磁盘和 CPU。用 `-threads 2`（输入）/`-threads 1`（输出）限制单进程并行度，避免 4 个进程把机器打满。

### 3.3 为什么证据要编号而不是直接给时间

模型对「第 137 秒」这种绝对时间不可靠，但对「[#42]」这种短 ID 很可靠。服务端把 `42` 映射回 DB 里的 `start/end`，模型只负责「选哪条」，不负责「算时间」。这是**把不可验证的输出变成可验证的选择**。

---

## 4. 边界情况与失败处理

| 场景 | 系统行为 | 说明 |
| --- | --- | --- |
| 无音轨 | 语音支路返回空；`hasAudio=false`；仍做视觉与报告 | 报告里 `transcriptSource=无音轨` |
| 无任何可解码画面 | `InvalidMediaException("没有可解码的视频画面")` | 任务失败，不发布半成品 |
| 音频全静音/ASR 返回空 text | 该段不产生证据；其余照常 | 空结果是正常结果，不是错误 |
| 一支失败 | 另一支继续跑完；`join` 抛错；临时目录在 finally 删除 | 不会「一支挂了立刻删目录」导致另一支读不到文件 |
| FFmpeg 超时（900 s） | `waitFor` 超时 → `destroyForcibly` → 失败 | 防止僵尸进程占 CPU |
| FFmpeg 退出码非 0 | 失败「视频画面解码失败 / 音轨解码失败」 | stderr 被丢弃，避免日志爆炸 |
| 抽帧时间戳与图片数不符 | `InvalidMediaException("抽帧时间戳与图片数量不符")` | 不猜，直接失败 |
| OCR 返回条目数不符 | `Rejected("期望 N 个画面条目，实际 M 个")` | 整批失败，重试整批 |
| OCR 返回重复/缺失 frameId | `Rejected` | 编号必须精确对应 |
| OCR 单帧文字 > 1000 字符 | `Rejected("单帧文字超过长度限制")` | 防模型灌水 |
| OCR 响应 finish_reason != stop | `Rejected("模型未完整输出结果")` | 截断的 JSON 不能信 |
| 单帧 JPEG > 512 KiB | `Rejected` | 控制多模态请求大小 |
| 图片上传一半失败 | 异常 → `removeFrames` 删除已上传帧 | 不留下孤儿对象 |
| 发布时 generation 失效 | `succeedWithChapters` 返回 false → `discard(frames)` | 旧执行不污染新结果 |
| 章节引用本窗之外的证据 | `Rejected("章节引用了本窗素材之外的证据")` | 程序校验，不靠模型自觉 |
| Critic 两次拒绝 | 任务失败，错误信息「修订后仍未通过证据审阅」 | 不无限修订 |
| 尾窗不足 120 秒 | `VideoWindow` 末窗 `end = duration` | 不会多解析不存在的片段 |
| 章节时间不连续/未覆盖全片 | `IllegalArgumentException`，事务回滚 | 发布前强校验 |

---

## 5. 面试可能问到的问题

### 5.1 基础

**Q1：为什么用 CompletableFuture，RocketMQ 不是已经异步了吗？**
两者解决不同问题：MQ 把「接收请求」和「执行任务」分开，让用户拿到 taskId 就能关页面；`CompletableFuture` 协调**同一任务内部**的两条支路。两路都只读源文件、各自产出证据，先发起再等待才有机会重叠「FFmpeg 解码」和「模型调用」的耗时。

**Q2：并行到底快多少？**
串行是 `ASR 总耗时 + OCR 总耗时`，并行是 `max(两路)` 加上下载/探测/报告。仓库里的历史 33.58 ms 是**提交接口**的 p95，不是解析加速比。要给出真实加速比，需要在同一台机器、同一批视频上对照串行/并行，固定抽帧数和供应商响应，记录两路耗时、整体 p50/p95 和失败数——这个实验我还没做，不能编数字。

**Q3：怎么证明两路真的并行？**
`ParallelVideoParserTest` 用 `CyclicBarrier(2)`：两个识别回调必须同时到达才放行，串行执行会在屏障处超时。另一个用例故意卡住抽帧，验证第一张图生成前 ASR 已经开始。

**Q4：为什么线程池只有 4 个线程？**
每个视频占 2 个（语音 + 视觉），`workers=2` 时最多 2 个视频。线程再多，FFmpeg 会抢 CPU、模型令牌桶会排队，吞吐不会提高。

**Q5：一支失败了，另一支还要跑完吗？**
要。否则调用方在另一支还在读 WAV/JPEG 时删临时目录，会得到随机的 IOException。`thenCombine` 保证两支都结束才返回，`finally` 才清理。

### 5.2 深挖

**Q6：ASR 的时间为什么只到 30 秒？**
接口是「一段音频 → 一段文本」，没有词级时间戳。30 秒是分段大小，所以证据行的精度就是 30 秒级。报告里如果出现「11.850 秒他说了 +56K」这种结论，就必须靠 OCR 或人工核对，不能假装 ASR 有这个精度。

**Q7：画面和语音同一时刻，怎么合并成一行？**
`TimelineAssembler` 先建 ASR 行，再把落在 `[start, end)` 内的帧/OCR 挂上去。这样一行同时有「语音 + 当时屏幕上的字 + 可回看的图」，引用一次就能看到三类证据。

**Q8：如果画面不在任何 ASR 行里（静音段、片头）？**
按 10 秒桶建视觉行，边界取「上一条 ASR 结束 / 下一条 ASR 开始」，保证不重叠且覆盖全片。所以纯画面视频也能形成完整时间轴。

**Q9：为什么要 `-copyts -start_at_zero` 和 metadata 里读 pts？**
`-ss` 默认会把输出时间重基到 0，丢失原片位置；`-copyts` 让时间戳跟着输入走，`trim=start=窗起点` 再精确裁剪，`-start_at_zero` 把容器起点归零，避免 `start_time` 非 0 的文件整体偏移。最后 `metadata=mode=print` 把每帧 PTS 打到文件里，Java 读它作为帧时间——而不是用「第几张 × 间隔」估算。

**Q10：抽帧为什么用 `scene>0.4` + 最小间隔 2 秒？**
纯固定 fps 会抽到大量重复画面；纯场景检测会在快速剪辑时爆量。组合起来：首帧必留，之后只在「场景分数 > 0.4 且距上一张 ≥ 2 秒」时留，再用 `-frames:v 12` 封顶。参数都进了解析版本，改参数会派生新版本。

**Q11：OCR 为什么 4 张一批，不是 1 张或 12 张？**
1 张：请求数 ×4，成本和延迟都高；12 张：单请求图片多、输出长，容易截断或漏帧，而且一张坏图拖累整批。4 张是「批量收益」和「失败半径」的折中。失败重试的是整批（step 名是 `ocr-{first}`），所以批次越小，重试越贵；越大，失败影响越大。

**Q12：模型返回的 frameId 对不上怎么办？**
直接 `Rejected`，不猜。多图请求要求逐帧返回、数量相等、编号唯一；单图请求兼容「直接返回 {frameId,text}」的旧格式（这是真实任务 #7 暴露的 bug，修复后可以复用已保存的 OCR 响应继续原任务）。

**Q13：legacy 章节报告为什么每窗一章？**
窗口边界 = 证据边界 = 时间轴边界，引用回查最直接；全片一次生成会超出上下文，且模型容易漏掉片尾。代价是章数多、调用多，所以用「每 12 章归并」来控制概览成本。timeline 走另一条路：按 300 秒/6000 字符批次摘要再合并成 3–15 章，成本降到约 8 次调用，代价是章粗、没有逐章要点。

**Q14：legacy 的 Writer 和 Critic 都用同一个模型，有意义吗？**
有意义但不完美。程序校验负责「引用是否存在、编号是否属于本窗」，Critic 负责「语义是否支持」，两者互补。但同一模型有相关性偏差，批准仍可能漏判——这一点在技术笔记里写明了，不吹成「双模型交叉验证」。

**Q15：发布为什么必须在一个事务里？**
否则会出现「章节有了、时间轴没有」「概览有了、章节没有」的半成品，前端读到的状态自相矛盾。发布时先 `UPDATE parse_task ... WHERE generation=? AND status='RUNNING'` 拿行锁，成功后再插子表，任何一步失败整体回滚。

### 5.3 反例与缺陷

**Q16：这套解析最大的瓶颈是什么？**
① 源视频完整下载到本地临时目录，2 GiB 视频要 2 GiB 磁盘 + 一次完整读；② legacy 章节报告是串行的（每章写+审），17 章就是 34 次模型调用；timeline 大纲只要约 8 次；③ 单实例只有 2 个视频并发。生产应该：边下边解析（管道）、章节并行（受出站令牌桶约束）、按 CPU 分片部署。

**Q17：为什么不做「边下载边抽帧」？**
FFmpeg 支持从 stdin/HTTP 读，但 seek 需要可随机访问；当前实现先落本地再 seek 最稳。要流式化，需要改成「顺序扫描 + 不 seek」的抽帧策略，或者用 MinIO 的 range 请求喂给 FFmpeg。

**Q18：长视频会不会 OOM？**
当前不会：帧文件在磁盘、WAV 按窗删除、证据是纯文本。真正的内存点是帧对象列表和章节素材（每窗最多 12 张 512 KiB 图片，约 6 MB）。但磁盘是硬约束。

### 5.4 系统设计延伸

**Q19：如何把解析做成可水平扩展的？**
任务已经通过 MQ 分发，worker 无状态（除了临时目录），加实例即可；锁保证同一视频只跑一个；瓶颈会转移到 FFmpeg CPU 和模型配额。进一步可以按「视频时长」分队列，短视频优先。

**Q20：如何支持直播/实时？**
当前是「完整文件 + 离线窗口」。实时要改成「流式分片 + 滚动窗口 + 增量发布」，时间轴要支持 append-only，索引要支持增量 upsert。这是另一个系统，不是加个参数能解决的。

---

## 6. 代码与证据索引

| 内容 | 位置 |
| --- | --- |
| 双路编排 | `server/src/main/java/com/videotrace/parse/ParseBranches.java` |
| 解析主流程 | `VideoParser.java` |
| FFmpeg/ffprobe | `MediaExtractor.java` |
| 窗口规划 | `VideoWindow.java` |
| 时间轴压行 | `TimelineAssembler.java` |
| 证据模型 | `VideoContext.java` |
| ASR/OCR | `DeepSeekAsr.java`、`DeepSeekOcr.java` |
| legacy 章节 Writer/Critic | `DeepSeekReports.java` |
| timeline 大纲 | `OutlineGenerator.java` |
| 并发与清理测试 | `server/src/test/java/com/videotrace/parse/ParallelVideoParserTest.java` |
| OCR 回归 | `DeepSeekOcrTest.java` |
| 章节回归 | `DeepSeekReportsTest.java` |
