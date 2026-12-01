# VideoTrace 面试技术笔记

## 用 CompletableFuture 并行构建 VideoContext

### 一分钟讲清流程

> 用户上传视频后，RocketMQ 消费者负责执行解析。它从 MinIO 下载一次原视频，用 ffprobe 读出轨道和时长。音频和画面从这时起就能独立处理。我用 Java 的 `CompletableFuture` 提交两路工作。音频一路用 FFmpeg 提取 WAV，交给 ASR 识别人声。画面一路用 FFmpeg 按镜头变化抽帧，再用 OCR 识别帧里的字。等两路都完成，再按原视频的时间组织为 `VideoContext`，供报告引用。这样用户既能看见结论，也能回到支撑它的那张图或那段语音。

### 从输入到证据

| 阶段 | 后端在做什么 | 面试时值得讲的细节 |
| --- | --- | --- |
| 准备 | 消费者取得已上传视频，把源文件下载到本地，探测时长与轨道。 | 同一份源文件能被两个独立的 FFmpeg 进程同时读取。 |
| 音频支路 | 转为 16 kHz 单声道 WAV，最长每 30 秒做一次 ASR。 | 保存每段的实际起止时间。无音轨就跳过 ASR，未识别出文字时该路可以为空。 |
| 画面支路 | FFmpeg 保留首帧并按镜头变化抽取 JPEG，再用 `deepseek-flash` 做 OCR。已抽取的帧每批最多 4 张，每窗有独立限额，默认 12 张。 | 每帧都须返回对应编号，识别到空白就不产生文字条目。画面中可见的字幕也能被读出，两帧之间的字幕可能漏掉。 |
| 汇合与报告 | 两路返回各自的结果，`VideoContext.evidence` 按视频时间组织 `FRAME`、`ASR`、`OCR` 三类证据。每章报告从本窗最多取 12 张图、160 段转写和 24 条 OCR。 | 画面和 OCR 是某一时刻的观察，ASR 覆盖一段时间。模型返回的是证据编号，服务端将有效编号换算为原始时间。 |

两路在读完源文件的轨道信息后就能并行。每条支路内部沿用批处理。新版音频支路按窗写出 WAV，再切段转写。画面支路完成各窗抽帧后，按全片帧序批量识字。这样一条支路可以在另一条仍在解码时开始识别。

例如，假设视频在 11.850 秒的图片里显示 `+56K`。OCR 可以记录“11.850 秒，画面上写着 +56K”。如果同期一段 ASR 只标注了 0 至 15 秒，就只能把这段语音定位到该区间。要判断“说话者在 11.850 秒读出了这个数字”，还需要更细的语音时间或人工核对。

核对实际请求时，通过 `GET /api/parse-tasks/{taskId}` 读 `timeline.context.evidence`。找一条来源为 `OCR` 的记录，看 `text`、`startSeconds` 和 `frameIndex`，再按该下标打开 `timeline.frames[].url`，即可检查文字与原图是否一致。ASR 条目另有 `endSeconds`，表示分段终点。旧版报告仍可按原任务 ID 查回。[上下文结构](../../server/src/main/java/com/videotrace/parse/VideoContext.java) · [OCR 识别](../../server/src/main/java/com/videotrace/parse/DeepSeekOcr.java) · [报告引用校验](../../server/src/main/java/com/videotrace/parse/DeepSeekReports.java)

### 面试官可能追问

**RocketMQ 都异步了，为什么还需要 CompletableFuture？**

RocketMQ 把接收请求和执行任务分开，用户拿到任务 ID 就能关掉页面。`CompletableFuture` 协调同一条任务内部的依赖。两路都只读取原视频，各自产出证据，先发起两路再等待，才有机会重叠解码与接口耗时。[任务消费入口](../../server/src/main/java/com/videotrace/parse/ParseWorker.java) · [双路编排](../../server/src/main/java/com/videotrace/parse/VideoParser.java)

**为什么要专门配线程池？一边先失败怎么办？**

FFmpeg 子进程、接口响应和限流等待都会占用工作线程。每个实例默认允许 2 个视频进入双路处理。信号量按视频占用名额，每个获准进入的视频提交两个 `supplyAsync`，共享 4 个专用线程，再用 `thenCombine` 汇合。即使一支已经失败，也要等另一支结束再删除临时目录，否则另一支可能正在读 WAV 或 JPEG。只有两支都成功才发布上下文。无音轨、未识别到文字属于正常的空结果。[支路线程池与汇合](../../server/src/main/java/com/videotrace/parse/ParseBranches.java) · [FFmpeg 输入和输出](../../server/src/main/java/com/videotrace/parse/MediaExtractor.java)

**并行会快多少？**

串行时两路耗时相加。并行时，较慢的一路决定最早能何时汇合，下载、探测和最终报告仍需单独计时。两个 FFmpeg 进程会竞争 CPU 和磁盘，外呼也可能等待令牌或重试。要给出实际提速，需要在同一台机器上用同一批视频对照串行与并行，固定抽帧数、供应商响应和并发度，记录两路耗时、整体 p50/p95 及失败数。历史的 33.58 ms 是模拟转写环境中提交接口返回任务 ID 的 p95，只适用于提交链路。[历史实验条件与逐请求数据](../evidence/parse-benchmark-2026-11-30.json)

**如何避免重复消息把识别费再花一遍？**

同一内容和解析版本共用任务，消费者拿到锁后复查状态。每个音频分段、OCR 批次和报告分别记账。恢复执行时，已经写入 MySQL 的成功响应直接复用。每次实际外呼都受 Redis 出站令牌桶约束。若供应商已接到请求而进程还没来得及记成功，重试仍可能产生一次额外调用。[外呼与重试](../../server/src/main/java/com/videotrace/parse/DeepSeekCalls.java) · [结果与执行代次](../../server/src/main/java/com/videotrace/parse/TaskStore.java)

**模型已经回了文字，为什么解析还能失败？**

真实任务 #7 只有 0 秒的一张 F0。模型返回了带 `frameId` 和 `text` 的 JSON 对象，旧解码器到外层取 `frames` 数组时失败。修复后，单图请求也接受这种对象，仍逐项校验编号和文字。多图请求必须逐帧返回，程序按编号关联时间戳。模型响应先于业务校验存入 MySQL，因此修复解码后可以继续原任务，复用保存的 OCR 和 ASR 响应。本地临时文件随执行结束清理，恢复时 FFmpeg 仍要重新抽帧和提取音轨。[OCR 解码与帧匹配](../../server/src/main/java/com/videotrace/parse/DeepSeekOcr.java) · [回归用例](../../server/src/test/java/com/videotrace/parse/DeepSeekOcrTest.java)

### 怎样证明两路确实同时运行

2026-11-30 运行 `ParallelVideoParserTest`，4 项全部通过。一个用例故意卡住 FFmpeg 抽帧，验证第一张图生成前 ASR 已经启动。另一个用例让同一段 9 秒视频的两个识别回调在 `CyclicBarrier(2)` 会合，串行执行会在屏障处超时。其余用例验证无音轨视频仍进行视觉识别，以及 ASR 已失败时，正在运行的 OCR 仍能读完图片，退出后才清理临时文件。[并发与清理测试](../../server/src/test/java/com/videotrace/parse/ParallelVideoParserTest.java) · [OCR 批次与错误引用测试](../../server/src/test/java/com/videotrace/parse/DeepSeekOcrTest.java)

从项目根目录运行以下命令，需 JDK 21 和可用的 FFmpeg、ffprobe。测试使用本地替身，生成的是用于核对流程的合成音调和切镜画面。评估实际 OCR 或语音识别质量时，另用有已知台词与字幕的素材人工核对。

```sh
python3 scripts/make-parse-fixtures.py /tmp/videotrace-fixtures
(cd server && VT_PARSE_FIXTURES=/tmp/videotrace-fixtures ./mvnw -s .mvn/central-settings.xml -Dtest=ParallelVideoParserTest,DeepSeekOcrTest test)
```

旧版 `ctx2` 的本机接口联调把屏障放在接收 ASR 和 OCR 的 HTTP 服务端，两个请求都到达后才允许返回。9 秒有声任务 #3 的报告引用首帧 F0、0–9 秒的转写 T0，以及 3 秒画面上的 OCR 文字 O1。无声任务 #4 只保留 0 秒帧 F0 与这一帧的文字 O0。两条任务共发出 2 次 ASR 请求（含一次 429 后重试）、2 次 OCR、2 次报告请求，重复提交时调用数不增加。这里验证了并行、证据归属与复用，真实识别质量和加速比待单独评估。[本机接口验收脚本](../../scripts/verify-deepseek.py) · [实验配置与复现步骤](../development-backlog.md)

## 全片分窗与受控章节报告

### 一分钟讲清流程

> 为了让片头密集切镜的视频也能分析到片尾，我先由 Java 按时长规划连续时间窗，每窗都有抽帧名额。两个并行分支产出的语音、画面和 OCR 保留原视频时间。每个窗口生成一章，我用 Spring AI 把本窗证据发给 DeepSeek，要求执行器为每个要点引用证据编号。服务端先校验编号，再让 Critic 用相同的截图与文字核对草稿，最多允许一次修订并重审。所有章节通过后才分层汇总、统一发布，用户可以从概览展开章节，回到对应原图或转写。[窗口规划](../../server/src/main/java/com/videotrace/parse/VideoWindow.java) · [章节工作流](../../server/src/main/java/com/videotrace/parse/DeepSeekReports.java)

**为什么既要程序校验，又要用 Critic？**

程序能检查“F2 是不是本章输入中的帧”，并用数据库记录确定它的时间。模型需要判断“F2 中的数字和单位能否支持结论”。Critic 收到原始材料、候选标题、摘要及要点，返回批准状态和具体修改意见。拒绝后执行器看原证据、草稿和意见修订；再次被拒则整份任务失败。两个角色共用同一模型，因此批准仍可能漏判。每个窗口首帧与局部抽样也可能错过一闪而过的画面，ASR 时间精度是音频分段级。

**长报告怎样汇总？新模型请求如何避免放大重试？**

每 12 章归并一组摘要，继续逐层归并至一份概览。每章都进入汇总，概览中的代表性引用最多 12 条；详细引用保存在每章。章节初稿、初审、修订、复审、分组概览各有独立步骤键。Spring AI 使用单次尝试策略，实际 HTTP 请求由统一的 Redis 令牌和 MySQL 检查点保护，重投按已完成步骤复用结果。概览、章节、要点和证据在同一代次受保护的事务中发布。模型已经处理、客户端尚未写入成功检查点时，仍有重复外呼窗口。[Spring AI 模型接入](../../server/src/main/java/com/videotrace/parse/ReportChat.java) · [持久化结构](../../server/src/main/resources/db/migration/V4__publish_chapters_and_evidence.sql)

**怎么验证？和下一阶段的追问有什么关系？**

回环测试观察到第一次模型请求返回 503，第二次成功，发送次数、Redis 令牌检查和 MySQL 尝试计数均为 2。章节测试故意给出跨窗证据编号、两次不批准的 Critic 结果，以及 13 章输入，分别验证拒绝错误引用、停止修订和尾章进入下一轮汇总。这些是协议及控制流证据。人工核对真实报告、长视频成本和吞吐仍待实测。[章节回归](../../server/src/test/java/com/videotrace/parse/DeepSeekReportsTest.java) · [协议测试](../../server/src/test/java/com/videotrace/parse/ReportChatTest.java)

复用已有 9 秒有声样片，在 3 秒一窗、每窗一帧的本机回环验收中，尾章能定位 6 秒的 OCR 和 6–9 秒的 ASR。再用已有 3 秒无声样片验证仅视觉证据时也能成章。两个任务合计完成 5 次写稿、5 次审阅和 2 次概览请求，包含一次有反馈的修订与复审；重复提交复用成果。这里的模型文案由 HTTP 替身给出，测试证明工作流确实按审阅结论改变执行路径。[本地验收参数与任务编号](../development-backlog.md)

章节和证据已经能按任务读取。后续问答计划先由后端检索，再把材料交给模型；已有材料不足时进入 ReAct 补查。对话记忆只保留必要的上下文与证据编号。[问答设计](../video-agent-design.md)

## 时间轴问答如何验证向量检索生效

解析完成后，MySQL 在同一事务保存时间轴、章节和待建索引作业。索引 worker 根据租约领取任务，查询时使用匹配的模型版本。普通问题复用同一个查询向量，先选章，再把 Qdrant 的语义排名和 Lucene 的关键词排名用 RRF 合并；引用从数据库原文和时间生成。[索引生命周期](../../server/src/main/java/com/videotrace/parse/IndexService.java) · [检索实现](../../server/src/main/java/com/videotrace/parse/RetrievalService.java)

验收向量接线时，使用已知向量和真实 Qdrant 容器断言目标行编号。仅检验“回答成功”会掩盖向量通道降级。四组对照再把语义检索收益与章节路由影响分开测量。在 32 分 48 秒的中文课上，BGE-M3 前十比 BM25 多找回 4 段、漏掉 1 段。全片混合找全 23 处标注证据；最多选两章时，一道需要三章的综合题被过滤掉第一章。这个结论来自固定字幕与章节、16 道可排名题；显式时间题和无答案题另计。[检索逐题对照](../evidence/bge-m3-transformer-zh/report.md) · [验收记录](../development-backlog.md#2026-12-01-时间轴问答验收)

## React 页面如何隔离不同视频的异步请求

用户选回文件时，上传逻辑先查服务端已确认的分片，命中秒传后用媒体 ID 查询现有解析任务。只有点击“开始解析”或“继续解析”才会提交任务。页面按媒体 ID 挂载解析组件，切换文件会取消旧的轮询；任务 ID 变化时也会清理章节请求、问答和索引定时器。这样即使先前的视频还在后台解析，页面也只呈现当前视频的结果。[上传组件](../../client/src/App.jsx) · [解析组件](../../client/src/ParseTimeline.jsx)

迁移验收使用同一套 Chromium 场景对照 Vue 和 React 的生产构建。浏览器实际运行哈希 Worker、发送分片并操作页面，测试服务记录请求次数与内容。旧报告中画面、语音和 OCR 同在第 6 秒时，点击 OCR 引用会命中屏幕原文。时间轴任务索引失败时仍能提问，点击回答的时间引用能定位证据，也能打开原帧。[浏览器回归](../../client/test/browser.cjs)

## 后续怎样维护这份笔记

后续有值得面试展开的功能，就在本文件追加同级专题。每个专题保留一段可口述的回答，写清关键输入输出、取舍、一个失败或边界场景，并链接实现和可复现的验证。实测指标附样例、环境和比较口径，待验证事项继续由开发清单跟踪。[开发清单与验收记录](../development-backlog.md)
