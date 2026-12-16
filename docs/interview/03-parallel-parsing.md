# 03 并行解析、时间轴证据与大纲

> **电梯陈述（30 秒）**：一个视频读一次、探测一次，然后语音和画面两路并行：语音按 120 秒窗提 16 kHz WAV、再按 30 秒分段做 ASR；画面按镜头变化抽帧、每窗最多 12 张。两路产出带**原视频时间**的证据（F/T 编号），汇合后按时间组织成时间轴。发布前把时间轴按 300 秒/6000 字符分批摘要，再合并成 3–15 章大纲，并写索引作业；证据、时间轴、大纲和状态在同一个事务里发布。解析时不做离线 OCR，需要看画面时由问答链路按需读取原帧。

对应简历条目：

> 并行解析：使用 CompletableFuture 并行执行 ASR 与关键帧抽帧，按原视频时间生成 start/end + src timeline，并用批次摘要生成可检索大纲，支撑引用回查。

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
       └─ TimelineAssembler.assemble(...) → List<TimelineEntry>（seq + 时间 + src）
            └─ OutlineGenerator.generate：300 s / 6000 字符分批摘要 → 合并成 3–15 章
                 └─ 发布：timeline + chapters + evidence + parse_index_job（同一事务）
```

### 1.1 两路各自做什么

| | 语音支路 | 画面支路 |
| --- | --- | --- |
| 输入 | 原片音轨 | 原片视频轨 |
| FFmpeg | `atrim` + `asetpts` + `aresample=16000`，单声道 PCM | `trim` + `select='eq(n,0)+gt(scene,0.4)*gte(t-prev_selected_t,2)'`，缩放 640×360 |
| 调用 | DeepSeek ASR，每 30 秒一段 | 不调用识别模型，只抽帧并上传 MinIO |
| 产出 | `Segment(start, end, text)` | `Still(time, path)` → `Frame(time, objectKey)` |
| 时间 | 段内偏移 + 窗起点，再 clamp 到窗尾 | 从 FFmpeg `metadata=mode=print` 的 `pts:` 解析原始时间 |
| 空结果 | 无音轨 → 跳过 ASR，`hasAudio=false`；有音轨但没识别出文字 → 没有 ASR 证据 | 没有任何可解码画面 → 任务失败 |

**关键点：两路都不改时间轴。** FFmpeg 用 `-copyts -start_at_zero` 保留原始 PTS，Java 只做「窗起点 + 段内偏移」的换算；画面时间直接取 metadata 里的 pts 微秒数。所以最终引用能精确跳回原片。

### 1.2 并行的边界在哪

```java
videos.acquire();                       // 一个视频一个许可，最多 2 个视频
var speech = submit(audio);
var frames = submit(vision);
return speech.thenCombine(frames, merge).join();   // 两路都结束才返回
```

- **为什么先 `acquire` 再提交两路**：如果按「每个分支各拿一个许可」，两个视频可能各拿到一个分支许可，互相卡住；按视频整对获取，保证每个获准的视频都有 2 个线程可用。
- **为什么 `thenCombine` 能保证「另一支结束后才清理」**：两个输入都有结果才完成（即使其中一个是异常），所以 `join()` 抛错时另一支已经结束，临时目录可以安全删除。
- **异常传播**：`CompletionException` 的 cause 是 `Exception`/`Error` 就原样抛出，让 `ParseWorker` 区分「媒体问题」和「系统问题」。
- **拒绝策略**：线程池有界队列 + 关闭时 `RejectedExecutionException` 转成 failed future，避免关停时 hang 住。

### 1.3 合并成时间轴

`VideoContext.from()` 先给每个证据编号：

| 编号 | 来源 | 时间 | 含义 |
| --- | --- | --- | --- |
| `F0`, `F1`… | FRAME | 某一瞬间 | 可回看的原帧 |
| `T0`, `T1`… | ASR | `[start, end)` | 一段语音 |

然后 `TimelineAssembler` 把它们压成「行」：

1. 每条 ASR 自成一行（30 秒一段）。
2. 画面如果落在某条 ASR 行的时间区间内，就**挂到那一行**（同一行可能同时有语音和画面）。
3. 否则按 10 秒桶（`timelineWindow`）建视觉行，起点取「上一条 ASR 的结束」和「桶起点」的较大者，终点取「下一条 ASR 的起点」和「桶终点」的较小者——保证行与行不重叠、且覆盖全片。
4. 按 start 排序，`seq` 从 0 开始编号，文本用 `\n` 连接，`src` 记录来源列表。

```json
{"seq": 17, "startSeconds": 510.0, "endSeconds": 540.0,
 "text": "接下来看注意力机制的公式",
 "src": [{"type":"ASR","id":"T17"},{"type":"FRAME","id":"F41","frameIndex":41}]}
```

**为什么行是「30 秒级」而不是逐句**：ASR 返回的是一段文本，没有词级时间戳；强行按标点切分会产生假精度。行级时间 = 证据的真实粒度，引用时不会假装精确到秒。

### 1.4 从时间轴到大纲与索引

```
OutlineGenerator.batches(rows, 300 s, 6000 字符)
  → 每批：【batch 摘要（≤600 字）+ 3–6 个关键词】（一次模型调用，step=outline-b-N）
  → 合并：【把相邻批次并成 target 章】（target = min(批次数, clamp(round(duration/600), 3, 15))，短于 10 分钟为 1 章）
  → 解析校验：firstBatch 必须连续、lastBatch 必须接上、最后覆盖全部批次
  → 失败：带 -repair 检查点重试一次；仍失败则按批次均分自动分段（不中断任务）
  → 发布：parse_timeline 行 + parse_chapter 大纲 + parse_evidence + parse_index_job
```

当前只发布时间轴和粗粒度大纲，不生成逐章报告，也不做 Writer/Critic 审阅。模型只负责摘要、主题词和章节边界；事实由时间轴证据行和问答引用校验兜底。章节标题、时段、摘要和关键词进入路由与检索，证据行保留原始时间和来源，引用编号由服务端换算回数据库时间。

**为什么这一层只发布一次**：任务状态、章节、要点、证据、时间轴和索引作业必须一起可见。发布先对 `parse_task` 做带 `generation` 和 `status='RUNNING'` 的更新拿行锁，再插子表；任何一步失败整体回滚，旧执行写不进新结果。

---

## 2. 数据流转

| 阶段 | 数据结构 | 时间语义 | 去向 |
| --- | --- | --- | --- |
| ffprobe | `Tracks(duration, videoIndex, videoStart, audioIndex, audioStart)` | 容器时长、轨道起始偏移 | 窗口规划、音频起点 |
| 抽帧 | `Still(timeSeconds, Path)` | FFmpeg 原始 PTS | 上传 MinIO、画面回看 |
| ASR | `Segment(start, end, text)` | 窗内偏移 + 窗起点 | 证据 |
| 证据 | `Evidence(id, source, start, end, frameIndex, text)` | 原片秒 | 时间轴装配、前端回看 |
| 时间轴 | `TimelineEntry(seq, start, end, text, src)` | 原片秒 | 检索、引用 |
| 章节 | `VideoChapter(index, start, end, title, summary, keywords)` | 连续半开区间 | 大纲、路由 |
| 帧对象 | `parse-frames/{taskId}/{generation}/{index}.jpg` | — | 前端 `<img>`、Agent 读图 |

### 2.1 一个 32 分钟视频的规模

| 项 | 估算 | 说明 |
| --- | --- | --- |
| 窗口 | 17 个（120 s） | 末窗 48 秒 |
| 帧 | ≤ 204 张 | 每窗 12 张上限，实际由切镜决定 |
| ASR 段 | ≤ 66 段（30 s） | 有音轨时 |
| 大纲调用 | 约 7 批 + 1 次合并 ≈ 8 次 | 300 s/批，末批可短 |
| 临时磁盘 | 源片大小 + WAV + JPEG | 源片是完整下载，2 GiB 视频需要 2 GiB 临时空间 |

---

## 3. 技术选型与思考

| 决策点 | 选择 | 备选 | 为什么 | 代价 |
| --- | --- | --- | --- | --- |
| 并发模型 | `CompletableFuture` + 专用线程池 | `@Async`、虚拟线程、消息拆分 | 两路是「同一任务内的依赖」，不是独立任务；需要精确控制池大小和汇合点 | 手写异常/清理逻辑 |
| 线程池大小 | `workers × 2 = 4` | 无界、CPU×2 | 每个视频占 2 个线程；有界队列防止任务堆积 | 超过 2 个视频要等 |
| 视频级限流 | `Semaphore(2, fair)` | 线程池直接限 | 保证「一个视频的两路」同时进入，避免半进半等 | 公平锁有轻微开销 |
| 抽帧策略 | 首帧 + 场景变化 + 最小间隔 | 固定 fps 抽帧 | 切镜处信息量最大；固定 fps 会重复/浪费 | 静止长镜头可能只留首帧 |
| ASR 分段 | 30 s | 整窗 120 s、词级 | 接口按段返回，30 s 与供应商上限/延迟匹配 | 时间精度只到段 |
| 大纲粒度 | 按 300 s/6000 字符批次摘要，合并 3–15 章 | 全片一次、固定字数切分、每窗一章 | 控制上下文和调用量，同时给问答一个可路由的粗目录 | 章较粗，没有逐章要点 |
| 画面文字 | 解析时不跑 OCR，问答按需看原帧 | 每帧跑 OCR/视觉描述 | 精简解析调用，保留原帧供 `read_frames` 和前端回看 | 纯视觉定位依赖先命中其他证据或显式时间 |
| 质量控制 | 时间轴和引用由程序校验 | 逐章 Writer/Critic | 问答引用必须来自实际证据行；逐章审阅会显著增加调用 | 大纲摘要质量依赖模型和检索校验 |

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
| 无音轨 | 语音支路返回空；`hasAudio=false`；仍抽帧并生成大纲 | `transcriptSource=无音轨` |
| 无任何可解码画面 | `InvalidMediaException("没有可解码的视频画面")` | 任务失败，不发布半成品 |
| 音频全静音/ASR 返回空 text | 该段不产生证据；帧照常保留 | 空结果是正常结果，不是错误 |
| 一支失败 | 另一支继续跑完；`join` 抛错；临时目录在 finally 删除 | 不会「一支挂了立刻删目录」导致另一支读不到文件 |
| FFmpeg 超时（900 s） | `waitFor` 超时 → `destroyForcibly` → 失败 | 防止僵尸进程占 CPU |
| FFmpeg 退出码非 0 | 失败「视频画面解码失败 / 音轨解码失败」 | stderr 被丢弃，避免日志爆炸 |
| 抽帧时间戳与图片数不符 | `InvalidMediaException("抽帧时间戳与图片数量不符")` | 不猜，直接失败 |
| 图片上传一半失败 | 异常 → `removeFrames` 删除已上传帧 | 不留下孤儿对象 |
| 发布时 generation 失效 | `publishTimeline` 返回 false → `discard(frames)` | 旧执行不污染新结果 |
| 大纲批次合并失败 | 带 `-repair` 检查点重试一次；仍失败则按批次均分自动分段 | 不中断整个解析 |
| 大纲时间不连续/未覆盖全片 | `IllegalArgumentException`，事务回滚 | 发布前强校验 |
| 尾窗不足 120 秒 | `VideoWindow` 末窗 `end = duration` | 不会多解析不存在的片段 |

---

## 5. 面试可能问到的问题

### 5.1 基础

**Q1：为什么用 CompletableFuture，RocketMQ 不是已经异步了吗？**
两者解决不同问题：MQ 把「接收请求」和「执行任务」分开，让用户拿到 taskId 就能关页面；`CompletableFuture` 协调**同一任务内部**的两条支路。两路都只读源文件、各自产出证据，先发起再等待才有机会重叠「FFmpeg 解码」和「ASR 调用」的耗时。

**Q2：并行到底快多少？**
串行是 `ASR 总耗时 + 抽帧总耗时`，并行是 `max(两路)` 加上下载/探测/大纲。仓库里的历史 33.58 ms 是**提交接口**的 p95，不是解析加速比。要给出真实加速比，需要在同一台机器、同一批视频上对照串行/并行，固定抽帧数和供应商响应，记录两路耗时、整体 p50/p95 和失败数——这个实验我还没做，不能编数字。

**Q3：怎么证明两路真的并行？**
`ParallelVideoParserTest` 用 `CyclicBarrier(2)`：ASR 回调和第一张帧图上传必须同时到达才放行，串行执行会在屏障处超时。另一个用例故意卡住抽帧，验证第一张图生成前 ASR 已经开始。

**Q4：为什么线程池只有 4 个线程？**
每个视频占 2 个（语音 + 视觉），`workers=2` 时最多 2 个视频。线程再多，FFmpeg 会抢 CPU、模型令牌桶会排队，吞吐不会提高。

**Q5：一支失败了，另一支还要跑完吗？**
要。否则调用方在另一支还在读 WAV/JPEG 时删临时目录，会得到随机的 IOException。`thenCombine` 保证两支都结束才返回，`finally` 才清理。

### 5.2 深挖

**Q6：ASR 的时间为什么只到 30 秒？**
接口是「一段音频 → 一段文本」，没有词级时间戳。30 秒是分段大小，所以证据行的精度就是 30 秒级。要声称「11.850 秒他说了某个数字」，只能靠人工核对或后续更细的语音时间，不能假装 ASR 有这个精度。

**Q7：画面和语音同一时刻，怎么合并成一行？**
`TimelineAssembler` 先建 ASR 行，再把落在 `[start, end)` 内的帧挂上去。这样一行同时有「语音 + 可回看的图」，引用一次就能回到原片段；需要确认画面细节时再由问答调 `read_frames` 读取原帧。

**Q8：如果画面不在任何 ASR 行里（静音段、片头）？**
按 10 秒桶建视觉行，边界取「上一条 ASR 结束 / 下一条 ASR 开始」，保证不重叠且覆盖全片。所以纯画面视频也能形成完整时间轴。

**Q9：为什么要 `-copyts -start_at_zero` 和 metadata 里读 pts？**
`-ss` 默认会把输出时间重基到 0，丢失原片位置；`-copyts` 让时间戳跟着输入走，`trim=start=窗起点` 再精确裁剪，`-start_at_zero` 把容器起点归零，避免 `start_time` 非 0 的文件整体偏移。最后 `metadata=mode=print` 把每帧 PTS 打到文件里，Java 读它作为帧时间——而不是用「第几张 × 间隔」估算。

**Q10：抽帧为什么用 `scene>0.4` + 最小间隔 2 秒？**
纯固定 fps 会抽到大量重复画面；纯场景检测会在快速剪辑时爆量。组合起来：首帧必留，之后只在「场景分数 > 0.4 且距上一张 ≥ 2 秒」时留，再用 `-frames:v 12` 封顶。参数都进了解析版本，改参数会派生新版本。

**Q11：大纲为什么按 300 秒/6000 字符分批，不直接全片一次？**
全片一次会超出上下文，而且模型容易漏掉片尾；每 120 秒窗一章又会把调用数放大。按批次摘要第一次拿到「每批的主题词和摘要」，再把相邻批次合并成目标章数，既控制上下文，也让章节边界来自内容而不是固定时间窗。成本约 7 批 + 1 次合并；目标是 3–15 章，短于 10 分钟只生成 1 章。

**Q12：大纲模型返回非法 JSON 或批次不连续怎么办？**
批次摘要和最终合并各用独立检查点，结构校验失败时带 `-repair` 步骤重试一次；仍不合法，服务端按批次均分自动分段，任务继续发布。发布前还会校验章节连续、覆盖视频全长。模型决定摘要内容，不能绕过时间轴和发布校验。

**Q13：为什么不做逐章 Writer/Critic 报告？**
问答的引用必须落到时间轴证据行，主要校验是「引用的行是否真实存在、时间是否来自数据库」。逐章报告和二次审阅会把一次解析从约 8 次模型调用放大到几十次，却不改善问答回查的证据链。当前只保留时间和引用强校验；确实需要详细报告时再作为独立能力讨论。

**Q14：发布为什么必须在一个事务里？**
否则会出现「章节有了、时间轴没有」「时间轴有了、索引作业没有」的半成品，前端读到的状态自相矛盾。发布时先 `UPDATE parse_task ... WHERE generation=? AND status='RUNNING'` 拿行锁，成功后再插子表，任何一步失败整体回滚。

### 5.3 反例与缺陷

**Q15：这套解析最大的瓶颈是什么？**
① 源视频完整下载到本地临时目录，2 GiB 视频要 2 GiB 磁盘 + 一次完整读；② ASR 按 120 秒窗串行调用，17 个窗就是 17 个音频窗口，受供应商延迟和令牌桶约束；③ 单实例只有 2 个视频并发；④ 大纲约 7 批 + 1 次合并模型调用。生产应该：边下边解析（管道）、音视频或大纲分片并行（受出站令牌桶约束）、按 CPU 分片部署。

**Q16：为什么不做「边下载边抽帧」？**
FFmpeg 支持从 stdin/HTTP 读，但 seek 需要可随机访问；当前实现先落本地再 seek 最稳。要流式化，需要改成「顺序扫描 + 不 seek」的抽帧策略，或者用 MinIO 的 range 请求喂给 FFmpeg。

**Q17：长视频会不会 OOM？**
当前不会：帧文件在磁盘、WAV 按窗删除、证据和时间轴是纯文本数据库行，大纲按批次处理。真正的内存点是时间轴行的列表和单批 prompt（6000 字符预算）。但磁盘是硬约束。

### 5.4 系统设计延伸

**Q18：如何把解析做成可水平扩展的？**
任务已经通过 MQ 分发，worker 无状态（除了临时目录），加实例即可；锁保证同一视频只跑一个；瓶颈会转移到 FFmpeg CPU 和模型配额。进一步可以按「视频时长」分队列，短视频优先。

**Q19：如何支持直播/实时？**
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
| ASR | `DeepSeekAsr.java` |
| 大纲 | `OutlineGenerator.java` |
| 并发与清理测试 | `server/src/test/java/com/videotrace/parse/ParallelVideoParserTest.java` |
| 大纲与版本回归 | `TimelinePublicationTest.java` |
| 发布与恢复回归 | `ChapterStorageIntegrationTest.java` |
