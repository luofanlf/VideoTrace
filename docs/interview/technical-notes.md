# VideoTrace 面试技术笔记

## 原视频和解析结果怎样分别到期

成功发布解析结果的事务同时记录两个期限。原片从该视频最近一次解析成功起保留 24 小时，每个任务的帧、转写、索引和会话从该任务成功起保留 30 天。历史任务沿用原成功时间。排队或正在解析的任务仍可读取原片。读取历史问答或重复查询上传状态都不会延长保留期。

上传查重按 MD5 找到媒体后，向 MySQL 核对原片是否仍可使用。到期后重新走分片上传，完整校验通过后恢复同一个媒体 ID，新的原片保留 24 小时。这个阶段仍可打开尚在 30 天内的原有会话。后台清理和补传互斥，补传使用新的对象键，旧版本的延迟删除不会删掉刚上传的原片。[上传查重](../../server/src/main/java/com/videotrace/upload/UploadService.java) · [原片回收](../../server/src/main/java/com/videotrace/upload/SourceRetention.java)

结果到期后，读取接口立即停止提供该任务的数据。后台在数据库事务中移除结果和会话，并保存待清理任务 ID，再按任务清理 MinIO 帧和向量索引。外部服务暂不可用时，后续扫描继续处理。重新解析会分配新的任务 ID，旧任务的清理只作用于原任务。[结果回收](../../server/src/main/java/com/videotrace/parse/ResultRetention.java) · [数据库迁移](../../server/src/main/resources/db/migration/V10__media_retention.sql)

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

解析完成后，MySQL 在同一事务保存时间轴、章节和待建索引作业。索引 worker 根据租约领取任务，查询时使用匹配的模型版本。全片概括与跨章综合在全片召回。普通问题复用同一个查询向量，先选章，再把 Qdrant 的语义排名和 Lucene 的关键词排名用 RRF 合并；引用从数据库原文和时间生成。[索引生命周期](../../server/src/main/java/com/videotrace/parse/IndexService.java) · [检索实现](../../server/src/main/java/com/videotrace/parse/RetrievalService.java)

验收向量接线时，使用已知向量和真实 Qdrant 容器断言目标行编号。仅检验“回答成功”会掩盖向量通道降级。四组对照再把语义检索收益与章节路由影响分开测量。在 32 分 48 秒的中文课上，BGE-M3 前十比 BM25 多找回 4 段、漏掉 1 段。全片混合找全 23 处标注证据；最多选两章时，一道需要三章的综合题被过滤掉第一章。这个结论来自固定字幕与章节、16 道可排名题；显式时间题和无答案题另计。[检索逐题对照](../evidence/bge-m3-transformer-zh/report.md) · [验收记录](../development-backlog.md#2026-12-01-时间轴问答验收)

放开综合题的章节过滤后，同一题原先漏掉的 05:32–05:37 排到第 2，编解码分工从第 5 到第 6，最终三处材料都保留。其余 19 题逐行排名与最终材料一致。这个收益来自搜索范围的变化，三组固定全片对照的 60 次请求逐题与原结果一致。范围规则只读取提问和已有大纲，无需额外模型调用。调试记录区分主动全片、选章和选章失败回退，能定位证据在哪一步丢失。[逐题复测](../evidence/bge-m3-transformer-zh/routing-v2/report.md)

## React 页面如何隔离不同视频的异步请求

用户选回文件时，上传逻辑先查服务端已确认的分片，命中秒传后用媒体 ID 查询现有解析任务。只有点击“开始解析”或“继续解析”才会提交任务。页面按媒体 ID 挂载解析组件，切换文件会取消旧的轮询；任务 ID 变化时也会清理章节请求、问答和索引定时器。这样即使先前的视频还在后台解析，页面也只呈现当前视频的结果。[上传组件](../../client/src/App.jsx) · [解析组件](../../client/src/ParseTimeline.jsx)

迁移验收使用同一套 Chromium 场景对照 Vue 和 React 的生产构建。浏览器实际运行哈希 Worker、发送分片并操作页面，测试服务记录请求次数与内容。旧报告中画面、语音和 OCR 同在第 6 秒时，点击 OCR 引用会命中屏幕原文。时间轴任务索引失败时仍能提问，点击回答的时间引用能定位证据，也能打开原帧。[浏览器回归](../../client/test/browser.cjs)

同一视频也可以分开聊几个主题。会话、消息和摘要存入 MySQL，按任务、解析代次和会话 ID 读取。V9 给原会话加上默认标记，旧客户端省略会话 ID 时仍会接着原来的记录提问。新版页面把视频 ID 放进地址，把选中的会话 ID 按任务和代次存在标签页里。切换时取消旧的历史请求，正在生成的回答按会话 ID 投递，所以回到原对话仍能看到它。[会话存储](../../server/src/main/java/com/videotrace/parse/ConversationStore.java) · [问答界面](../../client/src/AskPanel.jsx) · [并发与迁移测试](../../server/src/test/java/com/videotrace/parse/ConversationIntegrationTest.java)

## 单轮问答怎样使用大纲和证据

用户问“这段视频从开头到结尾讲了什么”时，系统把全片章节标题和紧凑摘要交给模型定位主题，同时从不同章节选取真实时间轴行。已有排名中的证据优先，缺少候选的章节补查当前解析代次的一行原文。明确时刻的问题保留直接查时间轴的路径，恰好落在两个章节交界时可见两章大纲。[检索路由](../../server/src/main/java/com/videotrace/parse/RetrievalService.java) · [上下文组装](../../server/src/main/java/com/videotrace/parse/ContextBuilder.java)

模型只能引用实际送入提示词的证据行。服务端核对正文行号与引用数组，再从同一份证据对象填写起止时间。只有图片的行在成功读取原帧之后才可支撑视觉回答。使用同一建索引版本、同一批证据和同一作答模型，启动两个实例切换 `VT_QA_INCLUDE_OUTLINE`，可以分别核对大纲对答案要点、引用支撑和 token 消耗的影响。[问答校验](../../server/src/main/java/com/videotrace/parse/QaService.java) · [配对评测工具](../../scripts/eval-answers.py)

### 闲聊与视频问答怎样分流

“分析一下这段视频”和“我上传的视频有啥”都触发全片概览。系统按分析对象区分范围：“分析刚才上传的视频”会重新查看全片，“分析刚才那个动作”会沿用上轮的时间或片段。即使字幕或关键词没有命中，系统也可以从当前视频的时间轴选取跨章节的代表行。对于只有画面的短片，首轮回答直接查看候选时间段的原帧，最多两张。返回的引用关联到实际读到的画面。用户追问“未找到相关片段是啥意思”时，后端直接解释该提示，这一轮保存在对话中，后续视频追问仍可引用之前的视频证据。[取帧与引用测试](../../server/src/test/java/com/videotrace/parse/QaServiceTest.java) · [提示说明](../../server/src/main/java/com/videotrace/parse/QaNotice.java)

同一个 `/ask` 接受两类消息。问候、致谢等明确社交表达直接生成回复；显式时间或视频内容问题直接检索。遇到可能是日常分享的开放表达，模型先读当前消息和最近的闲聊。能按闲聊回应时，同一次调用就返回答案；需要视频事实时，后端重新用检索结果作答并校验引用。该判断计入每轮最多两次模型调用的预算。闲聊分支不会读视频原文或附帧，返回空引用列表；视频问答沿用原有的证据不足处理。[消息意图](../../server/src/main/java/com/videotrace/parse/ChatIntent.java) · [作答与引用](../../server/src/main/java/com/videotrace/parse/QaService.java)

页面按实际发送顺序恢复所有消息。数据库另外为视频问答编号，升级时把既有消息保留为视频轮。中间插入多轮寒暄后，后端仍可回查最近的视频提问和原始证据，视频摘要也只使用视频轮次。[会话集成用例](../../server/src/test/java/com/videotrace/parse/ConversationIntegrationTest.java)

## 从固定三步演进到有界 ReAct 怎样控制成本

固定三步 RAG 的失败通常不是排序错，而是“只查一次就到答”。多跳、时序、计数题需要先看一批证据，再根据缺口补查。M1 把在线编排换成有界 ReAct：模型每轮从 `search`、`read_range`、`read_chapter` 中选一个工具，或返回最终 JSON；Java 只执行白名单工具，并限制 3 轮 Plan、3 次工具、20 秒和 4 次模型调用。[编排器](../../server/src/main/java/com/videotrace/parse/agent/AgentOrchestrator.java) · [工具注册](../../server/src/main/java/com/videotrace/parse/agent/AgentToolRegistry.java) · [状态提示](../../server/src/main/java/com/videotrace/parse/agent/AgentPrompt.java)

关键是把“模型能做什么”和“系统允许什么”分开。模型可以选择查询词、章节或时间区间；服务端校验章节编号、时间范围、工具参数、证据行号和正文 `[#n]`。工具返回值先写入 `AgentState`，最终答案只能引用状态里实际出现过的行号。参数相同的工具调用按签名去重；第一次重复只插入“重复调用已忽略”观察并进入下一轮 Plan，第二次仍重复或 Plan 用尽才回退现有 one-shot。`read_chapter` 的输出同时标注“第 N 章”和 0 起的 `chapterIndex`，避免模型把第 1 章误当成 index 1 后再次调用同一参数。格式错误或参数错误最多修复一次，之后回退现有 one-shot。模型调用放在虚拟线程里，用剩余 deadline 等待，超时不会把请求拖过单题预算。[工具实现](../../server/src/main/java/com/videotrace/parse/agent/tools) · [证据状态](../../server/src/main/java/com/videotrace/parse/agent/AgentState.java) · [问答接入](../../server/src/main/java/com/videotrace/parse/ConversationService.java)

`VT_QA_AGENT=true` 时 `/ask` 返回 `agent` trace，关闭时字段省略，原有路径不变。单测覆盖两轮检索后作答、上一轮证据直接作答、非法工具、格式修复、重复调用的一次恢复与二次回退、参数错误、引用修复、预算耗尽、模型不可用和 deadline 超时。2026-12-04 启动 Compose 的 MySQL/Redis 后，后端 264 项全部通过、0 跳过；其中真实 MySQL 验证了 V11 迁移和启用 Agent 的 `/ask` 分支。随后在冻结的 32 分钟课程上跑了 10 道文本题：Agent 与 one-shot 严格正确率都是 9/10，引用有效率 10/10，Agent 没有 fallback；单跳题 Agent 8/8、one-shot 7/8，跨章题 Agent 1/2、one-shot 2/2。Q14 的缺口是最终证据里没有保留 Add & Norm 的 #60，说明 3 轮/12 行预算对三块证据仍偏紧；Agent token 约为 one-shot 的 2.23 倍，也还没压到 2 倍以内。视觉题 Q16 和 trace 持久化已在 M2 跑通；30 题共享 benchmark 也已完成，结论和置信区间见 30 题报告。[十题对照](../evidence/agent-mvp/report.md) · [编排回归](../../server/src/test/java/com/videotrace/parse/agent/AgentOrchestratorTest.java) · [工具回归](../../server/src/test/java/com/videotrace/parse/agent/tools/AgentToolsTest.java) · [开发清单](../development-backlog.md)

## 视频画面怎样进入有界 ReAct

文本检索只能定位“哪一行提到了这件事”，无法确认图表里的数字、动作或颜色。M2 增加 `read_frames`：模型先 `search`/`read_range` 找到候选行，再用 `seqs` 请求 1–2 张原帧；服务端只从当前任务和当前代次读取 JPEG，单张 512 KiB，最多 2 张。原帧与对应 `EvidenceRef` 一起返回，模型在下一轮 Plan 收到“图 1 对应 [#4]”的映射，引用仍按行号校验。[取帧工具](../../server/src/main/java/com/videotrace/parse/agent/tools/ReadFramesTool.java) · [取帧适配器](../../server/src/main/java/com/videotrace/parse/AgentKnowledgeAdapter.java) · [图片模型适配](../../server/src/main/java/com/videotrace/parse/AgentModelAdapter.java)

画面输入不是自由多模态循环：每轮仍只选一个工具，原帧预算 2 张，图片只进入紧接着的 Plan 调用。这样图片不能被无限重看，也不会把 JPEG 写进 trace。Q16 中 Agent 实际调用了 `read_frames`，读到第 139 秒的“你/好/吗”三个圆点，回答“好”字下方是蓝色；参考答案是“浅蓝色”，严格口径只算部分正确。one-shot 在同一题也会因视觉关键词抓 1 张帧，因此这题只能证明取帧/引用/页面链路可用，不能单独证明 Agent 更好。[Q16 记录](../evidence/agent-mvp/m2-visual-and-trace.md)

调查过程本身要能回看。`qa_agent_run` 保存状态、轮数、工具次数、耗时和完整 `trace_json`，回答消息保存后回填 `message_id`；历史接口按 message 读取最新 trace，AskPanel 用原生 `button` + `aria-expanded` 默认折叠，刷新后仍能展开。默认不自动展开最新回答，答案仍是页面主角。[运行存储](../../server/src/main/java/com/videotrace/parse/agent/AgentRunStore.java) · [历史查询](../../server/src/main/java/com/videotrace/parse/ConversationStore.java) · [调查过程组件](../../client/src/AgentTrace.jsx)

后端 276 项、前端 27 项单测和 8 个 Chromium 场景通过，覆盖原帧读取、图片调用、trace 落库、历史恢复、默认折叠、刷新回看和时间轴跳转。30 题 A/B/C 已跑：A 21/30、B/C 25/30，C 忠实 29/30；正确率提升 +13.3pp，但 95% CI 跨 0，token 2.40 倍、跨章/全局未赢。随后扩到 60 题（30 dev + 30 holdout）：holdout A 24/30、B 28/30、C 27/30，Faithful 24 vs 28/28，token 2.27–2.34 倍；A→B +13.3pp p≈0.125，仍不显著。检索-only 56 题上 HYBRID_GLOBAL R@10 0.914、HYBRID_ROUTED 0.869、DENSE 0.874；holdout R@10 只有 0.83–0.90，说明 20 题的 100% 不能外推。结论仍是 opt-in，跨视频 holdout 待做。[M2 记录](../evidence/agent-mvp/m2-visual-and-trace.md) · [30 题报告](../evidence/qa-benchmark-30/report.md) · [60 题报告](../evidence/qa-benchmark-60/report.md)

## 上下文 token 基线（D0）

上下文升级先做观测，不先改行为。`TokenEstimator` 用保守估算把现有 prompt 折算为 token，`ContextStats` 和调试 trace 新增 `contextTokens`；60 题 one-shot 基线为字符平均 2739.7、p95 3223，估算 token 平均 1840.6、p95 2081。只统计单次模型调用且无原帧的 57 题，实际 prompt 平均 1579.3，估算平均误差 17.85%；视觉题和二次调用题单独排除，避免把图片 token 或多调用总量混入误差。以 16k 试点预算计算，平均利用率 11.5%，说明当前 8k 字符预算远低于上限，不能直接把预算放大到 128k。30 轮合成会话仍受 8k 字符上限约束。D1 用 D0 的 57 个单调用无帧样本校准为 `estimatedPromptTokens = 260 + 0.72 × estimatedContextTokens`，在 D0 样本上平均误差降到 0.99%；同时新增 `ContextManifest` 记录 context/prompt token、利用率和 section 字符，默认 16k shadow 预算，但不改变拼装或答案。D2 增加 L1：利用率进入 50%–70% 时只把当前证据行文本从 400 收紧到 200 字符，保留全部 seq/证据行；压缩前后校验可见 seq 与证据行，不一致就回滚。D3 增加 L2：70%–83% 时复用最近两轮窗口，摘要 500→250、历史 1200→600，最近两轮和所有引用证据不变。D4 增加 L3：≥85% 时进一步收紧当前证据/摘要/历史/大纲/上一轮文本，83%–85% 作为死区；仍超预算再做一层 hard pass，所有级别都保留证据 seq/行，异常回滚。50 轮 3000 token 压力测试压缩后低于 100%。D5 在 2500 token 试点预算下完成 60Q on/off 和 20/30/50 轮 live：正确率 47→45（-3.3pp）、Faithful 50→49、token -7.6%；长会话 token -6.3%/-6.6%/-6.9%，只触发 L1/L2，未进入 L3。未达到 ≥30% token 降幅和 ≤2pp 质量损失目标，因此默认保持 `VT_QA_CONTEXT_L1=false`、预算 16000，压缩只作 opt-in；L3 保留在单测和合成压力场景，等更长上下文再验证。校准只来自 task 155，D5 需要用长会话和新视频重校。[升级计划](../context-memory-upgrade.md) · [D1 校准](../evidence/qa-benchmark-60/context-d1-calibration-2026-12-04.json) · [基线 JSON](../evidence/qa-benchmark-60/context-baseline-d0-2026-12-04.json) · [估算器](../../server/src/main/java/com/videotrace/parse/TokenEstimator.java)

## 面试复习包（2026-12）

按简历六条拆成「链路 → 数据流转 → 选型 → 边界 → 追问」的独立文档，并附一页纸架构图。本笔记保留按专题的技术事实，复习包负责面试叙事和数字核对；新增结论仍先写进本笔记，再同步到对应专题。[总览与简历核对](README.md) · [架构图](architecture.md) · [上传与幂等](01-upload-idempotency.md) · [异步与限流](02-async-and-rate-limit.md) · [并行解析](03-parallel-parsing.md) · [混合检索](04-hybrid-retrieval.md) · [有界 ReAct](05-bounded-react-agent.md) · [上下文与记忆](06-context-memory.md)

## B 站播放页和视频直链怎样复用本地上传的媒体 ID

B 站播放页只保留 BV 或 av 编号和分 P 参数。`b23.tv` 短链跳转可能丢失 `p`，目标页缺少这个参数时从原短链补回。服务端通过 `ProcessBuilder` 传入规范化后的单视频 URL，限定 yt-dlp 使用 B 站提取器并禁用播放列表。下载器在独立临时目录中调用 FFmpeg 合并音视频，服务端对最终 MP4 计算 MD5，并复用 ffprobe 探测。每个实例同一时间处理一个链接，B 站下载和合并限时 15 分钟。[B 站下载器](../../server/src/main/java/com/videotrace/upload/BilibiliDownloader.java)

同一段视频可以有多个临时签名链接，链接里的文件也可能更新。服务端把下载内容写入临时文件，边写边计算整文件 MD5，按实际字节数限制到 2,050 MiB。OkHttp 只连接通过公网地址检查的目标，每次跳转重新校验，最多跟随三次。下载后复用解析器的 ffprobe 探测容器、视频轨道和时长，避免把播放页当作视频入库。[直链入口](../../server/src/main/java/com/videotrace/upload/VideoLinkImporter.java) · [媒体探测](../../server/src/main/java/com/videotrace/parse/MediaExtractor.java)

拿到摘要后，直链导入与分片合并使用同一把 Redisson 写锁。在锁内复查原片状态，已有可用原片就返回原媒体 ID。否则将文件写入 MinIO，回读校验 MD5 后才登记到 MySQL。原片过期时沿用补传的对象键规则。重复导入仍会下载文件，去重节省的是重复存储与后续解析。[媒体登记](../../server/src/main/java/com/videotrace/upload/UploadService.java) · [对象校验](../../server/src/main/java/com/videotrace/upload/UploadObjects.java)

设置 `VT_PARSE_FIXTURES` 和 `VT_FFPROBE` 后，[后端测试](../../server/src/test/java/com/videotrace/upload/VideoLinkImporterTest.java)用受控 HTTP 响应和真实 MP4 验证探测、签名参数剔除与临时目录清理，并用存储替身检查去重和发布顺序。[Chromium 测试](../../client/test/browser.cjs)在 375 像素宽度下纠正错误链接后进入原解析面板，确认没有自动提交解析。

2026-12-14 在本机 19090 工作台用 yt-dlp 2026.12.12 导入[授权课程第 13 分 P](https://www.bilibili.com/video/BV1JA411c7VT/?p=13)，再用 [b23.tv 短链](https://b23.tv/BV1JA411c7VT?p=13)复测。两次均返回媒体 ID 659，文件大小 55,752,181 字节。独立下载的 MP4 经 ffprobe 检测为 960×720 H.264、AAC、1967.751610 秒，作为本地文件上传也命中 ID 659。这个结果依赖合并后的字节相同，切换清晰度或编码后需重新计算摘要。

## 后续怎样维护这份笔记

后续有值得面试展开的功能，就在本文件追加同级专题。每个专题保留一段可口述的回答，写清关键输入输出、取舍、一个失败或边界场景，并链接实现和可复现的验证。实测指标附样例、环境和比较口径，待验证事项继续由开发清单跟踪。[开发清单与验收记录](../development-backlog.md)
