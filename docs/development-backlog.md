# VideoTrace 开发清单与验收记录

legacy 报告与 timeline 问答均可按配置运行。timeline 已接入 BGE-M3 兼容 embedding、Qdrant 和 Lucene BM25；真实 BGE-M3 已在一段 32 分 48 秒中文课上完成四组检索对照；自动转写、生成答案质量和供应商费用仍待核对。[实施单](timeline-architecture-review.md)

## 里程碑

| 交付项 | 状态 | 验收条件与证据 |
| --- | --- | --- |
| 文件分片上传与断点恢复 | 已完成 | 按整文件 MD5 查回进度，仅上传缺片；重复合并返回相同媒体 ID。[上传协议和回归用例](upload.md) |
| 1. 从成品视频生成时间轴 | 已验证 | 9 秒有声样例生成 0、3、6 秒三张可读取的 JPEG 和一段 0–9 秒的模拟转写。静态无声样例保留首帧、跳过转写。非视频文件返回可读的失败原因。[样例生成器](../scripts/make-parse-fixtures.py) |
| 2. RocketMQ 异步调度与页面 | 已验证 | 用户点击后得到 `202` 和任务 ID。Broker 离线时任务已落库并可查为 `QUEUED`，恢复后原任务完成。本次演练中，同一任务 ID `456` 从 `QUEUED` 变为 `SUCCEEDED`，整个过程未重提任务或重启应用。前端可在重新选择同一文件时查回结果，覆盖旧轮询取消、错误和 429 恢复。[页面测试](../client/test/parseTask.test.js) |
| 3. 内容级去重与消费幂等 | 已验证 | 两个应用实例对同一份内容换名并发提交 10 次，仅创建 1 个任务；FFmpeg 启动 2 次（抽帧、提取音轨各 1 次），模拟转写调用 1 次。结果提交后又消费 3 条重复消息，这两项计数均未增加。并行启用最多保留 1 帧的新版本，同一媒体在旧版查回 3 帧，在新版生成 1 帧和独立任务 ID。[双实例验收](../scripts/verify-parse.py) |
| 4. 双令牌桶与转写退避 | 已验证 | 48 份不同内容、16 并发提交，入口 21 次接受、27 次返回 429，拒绝的请求未建任务。`429 → 503 → 200` 调用 3 次后成功，持续 503 调用 3 次后失败，401 只调用 1 次。另有真实 Redis 和模拟 HTTP 的同负载对照。[入口验收](../scripts/verify-parse-admission.py) · [限流对照](../server/src/test/java/com/videotrace/parse/ParseLimitsIntegrationTest.java) |
| 5. DeepSeek 语音识别与图文报告 | 旧版接口与真实报告已验证，内容质量待核对 | 2026-11-30 对旧版报告运行本地接口验收通过。有声任务 #1 的 3 张 JPEG 与时间轴画面哈希一致，同一段 WAV 收到 429 后重试成功，报告引用首帧和 0–9 秒音轨。无声任务 #2 仅凭首帧生成报告，ASR 调用数为 0。两份报告共调用模型替身 2 次，重复提交均复用原任务。后续真实任务 #5 已返回一份含两个画面引用的报告。识别质量、报告忠实度与费用仍需人工核对和账单证据。[ASR 测试](../server/src/test/java/com/videotrace/parse/DeepSeekAsrTest.java) · [报告测试](../server/src/test/java/com/videotrace/parse/DeepSeekReportsTest.java) · [本地协议验收脚本](../scripts/verify-deepseek.py) |
| 6. 并行 ASR、关键帧 OCR 与 VideoContext | 本地全链路已验证，真实 OCR 质量和提速待验证 | 2026-11-30 后端 37/37、前端 20/20 通过。隔离环境中，9 秒有声任务 #3 生成 3 张帧图，报告引用 F0（0 秒）、T0（0–9 秒）和 O1（3 秒）。无声任务 #4 有一帧，F0 和 O0 同在 0 秒，ASR 跳过。两任务合计 ASR 请求 2 次（含 1 次 429 重试）、OCR 2 次、报告 2 次，重复提交没有新增调用。接口屏障验证同一视频的 ASR 和 OCR 请求同时在途。四项解析器并发回归另覆盖单支失败时的清理。[面试讲解](interview/technical-notes.md) |
| 7. 全片分窗与受控章节报告 | 本机全链路已验证，真实内容质量待核对 | 复用已有 9 秒样片，窗口设为 3.013 秒且每窗 1 帧，定向测试得到 0、3.1、6.1 秒的画面，分窗音频覆盖 9 秒。浏览器验收覆盖按需展开尾章与命中 OCR 原文，前端 21 项回归通过。5 个章节单测覆盖窗口内外引用、审阅拒绝后的单次修订、二次否决、空窗和 13 章逐级汇总。Spring AI 回环 HTTP 测试验证图文输入、JSON 模式、503 后仅有两次实际调用；5 个调用回归验证持久化重试。[章节用例](../server/src/test/java/com/videotrace/parse/DeepSeekReportsTest.java) · [Spring AI 协议测试](../server/src/test/java/com/videotrace/parse/ReportChatTest.java) |

### 2026-12-01 时间轴问答验收

本轮完整回归使用 JDK 21 和隔离服务。后端 81 项、前端 25 项、Python 评测脚本 2 项全部通过，后端没有跳过测试。最终 JAR 分别以 timeline 和 legacy 启动；原报告脚本完成有声及无声样片、429 重试、Critic 修订、引用与任务复用检查。

- 隔离的 MySQL、Redis、MinIO、RocketMQ、Qdrant v1.18.2 和实际 Lucene 参与联调。9 秒合成片生成 3 条带来源的时间轴和一章大纲，在线向量、BM25、混合排名及路由均通过行号断言。语音、问答和 embedding 由回环 HTTP 替身提供。关闭测试 Qdrant 后，线上路由的查询通过 Lucene 返回正确行，诊断字段为 `dense=false`。[端到端脚本](../scripts/verify-timeline.py)
- 对已建索引的任务原地重建，ASR、大纲和 embedding 新增调用均为 0。数据库用例覆盖待建作业接续、租约到期后的接管及过期 worker 回写。[索引测试](../server/src/test/java/com/videotrace/parse/IndexJobIntegrationTest.java)
- 浏览器完成上传、解析和提问。输入 `00:07 讲了什么？` 得到 6–9 秒的引用，时间轴锚点存在，对应原帧返回有效 JPEG。模型替身用于验证这条交互链。
- 四组评测脚本已在同一合成任务运行，2 道普通检索题全部完成四组配对，1 道时间题单独通过。另用真实 BGE-M3 在 32 分 48 秒的中文课上跑了 20 道题。16 道可排名题的全片 BM25、全片向量、全片混合、选章混合 Recall@10 分别为 78.1%、93.8%、100%、97.9%，最终找齐证据分别为 13、15、16、15 题。两道显式时间题均通过，两道材料不足题各组均返回候选，未测生成和拒答。题单、两轮排名、热重放耗时与测试边界见[真实长视频的逐题报告](evidence/bge-m3-transformer-zh/report.md)。标注与运行方法见[四组验收](timeline-architecture-review.md#73-评测集)。

新增事项从“待开发”开始。实现可运行后标“待验证”。通过对应场景后标“已验证”，填写日期、命令、样例和观察值。调整解析版本、队列或容量后，把受影响的验收项退回“待验证”并补充本轮结果。涉及并发、数据一致性、性能取舍等值得面试讲解的改动，验收时同步更新面试技术笔记，关联代码与对应的实测记录。

## DeepSeek 报告的验收口径

**新版分窗验收（2026-11-30）。** 本次直接复用已上传流程使用的两份样片，模型使用本机 HTTP 替身。单窗 3 秒、每窗 1 帧的隔离任务 #20 将 9 秒有声视频分成 3 章，尾章引用 6 秒处的 OCR O2 和 6–9 秒的 ASR T2。无声任务 #21 生成一章，引用 0 秒处的 OCR O0，跳过 ASR。两份任务共发出 4 次 ASR（含一次 429 重试）、2 批 OCR、5 次章节撰写、5 次章节审阅、2 次概览请求。第一次草稿被拒后修订并通过复审，重复提交沿用原任务。后端 46/46、前端 21/21 通过；Chrome 使用受控接口数据验证按需加载尾章、查询失败后重试和同一时刻 OCR 引用的准确跳转。模型用量与付费服务内容质量仍待实际用量记录和人工核验。[端到端脚本](../scripts/verify-deepseek.py) · [受控章节生成](../server/src/main/java/com/videotrace/parse/DeepSeekReports.java)

2026-11-30 使用本机配置访问 DeepSeek 官方 `GET /models` 得到 HTTP 200。随后本机旧版云端任务 #5 为一段 15.909 秒视频生成了真实报告，2 个要点分别引用 0 和 11.850 秒的画面，该样例识别出的语音文本为空。它验证了旧版报告能生成与定位，OCR 和人声识别质量需用新版样例单独核对。

**单帧 OCR 回归。** 任务 #7 的原视频长 12.003854 秒，仅抽到 0 秒的 F0。已保存的 OCR 响应以 `stop` 正常结束，直接返回含 `frameId` 和 `text` 的对象。旧解码器强制读取外层 `frames` 数组，因而未能把文字写入时间轴。修复后的解码器离线读取了同一份响应，产出 0 秒处的 624 个 Unicode 码点。兼容条件是请求恰好一帧且编号吻合。任务 #7 的 ASR 和 OCR 响应均已保存，本机查询已返回 `retryable: true`。用户继续后可核对实际报告。[单帧与错误编号回归用例](../server/src/test/java/com/videotrace/parse/DeepSeekOcrTest.java)

隔离环境用一段有音轨的单窗视频构造旧版失败任务 #32。调用继续接口后，原任务以第二代执行完成并发布一章，时间轴保留两种识别结果。模型替身收到 0 次新增 ASR、0 次新增 OCR、3 次报告调用（撰写、审阅、概览各一次）。后端 52 项与前端 22 项测试全部通过。[数据库恢复测试](../server/src/test/java/com/videotrace/parse/ChapterStorageIntegrationTest.java) · [带单帧响应的端到端验证](../scripts/verify-deepseek.py)

- **配置与复用。** 默认 `VT_PARSE_PROVIDER=deepseek`。密钥写入项目根目录本地 `.env` 的 `DEEPSEEK_API_KEY` 后重启。缺少密钥时上传和任务查询仍可使用。提交新解析应返回 503，新增任务和供应商请求数均为零。默认分窗配置使用 `ds-<修订名>-chap3`；非默认采样参数会派生独立版本。旧版 `ctx2` 结果仍可读取。切换模式后可按任务 ID 查回旧结果。[启动方式和接口](../README.md)
- **检查时间依据。** 画面、OCR 和 ASR 使用原视频的绝对时间。每章取本窗至多 12 张 JPEG、24 条 OCR 和 160 段 ASR，语音区间按交集选取。章节生成器返回证据编号，程序校验本窗编号并还原原始时间。Critic 再对照原材料检查各条主张，最多要求修订一次。无证据窗记录覆盖时段及材料缺失。识别和语义质量需用已知内容视频人工评估。
- **故障恢复。** 每个音频分段、OCR 批次、章节初稿、Critic、修订与分组概览分别拥有 3 次外呼额度，重试和首次外呼都消耗同一出站令牌桶的令牌。MySQL 保存各步骤的尝试次数和成功响应，并记录重试等待时间。重新消费后，已写入成功响应的步骤直接复用，未完成步骤使用剩余次数。如果供应商已经处理请求、应用尚未保存响应时进程退出，恢复后仍可能重复外呼。

复现 DeepSeek 接口联调时，在项目根目录准备独立的 MySQL、Redis、MinIO 与 RocketMQ 测试配置并导出到当前终端，使用新构建的 JAR。下列应用实例使用本地测试凭据，所有模型请求都发往由验收脚本启动的 HTTP 替身。

```sh
VT_PARSE_WINDOW_SECONDS=3 VT_PARSE_FRAMES_PER_WINDOW=1 \
VT_PARSE_PROVIDER=deepseek DEEPSEEK_API_KEY=contract-test java -jar server/target/videotrace.jar \
  --server.port=29090 --videotrace.deepseek-base-url=http://127.0.0.1:29092
```

待应用启动后在第二个终端指向已有的两个样例。脚本以 3 秒一窗、每窗 1 帧验证章节覆盖、绝对时间、报告调用协议及重复提交。接口替身返回约定文字，用于检查流程与引用。

```sh
python3 scripts/verify-deepseek.py --base-url http://127.0.0.1:29090 --stub-port 29092 --fixtures .local/fixtures
```

## 三条简历描述的证据

1. **MD5、Redisson 与幂等消费。** 服务端使用已校验的整文件 MD5 和解析版本建立 MySQL 唯一键。消息可以重复送达，消费者在取得 Redisson 锁后复查终态，按执行代次提交时间轴。上述 10 次并发和 3 次重投可证明相同版本复用了结果。重投测试通过重新发送已完成任务的消息，模拟消费确认丢失。真实供应商处理请求与本地保存响应之间仍有重复计费窗口。
2. **限流与重试。** 同样 12 个独立任务、2 个工作线程，放宽令牌桶时实际外呼 12 次，受限组接受 4 个、拒绝 8 个，实际外呼 4 次，首末外呼相隔约 1 秒。此对照使用真实 Redis、本地 HTTP 转写和模拟任务存储，上面的 48 文件测试另行验证 HTTP、MySQL 和 MQ 链路。面试可说明单位时间出站速率、拒绝数与重试上限。真实费用需通过供应商用量和账单验证。
3. **异步提交延迟。** 指标从客户端开始 POST 计至收到已持久化的任务回执。上传、缓存命中和轮询不计入该指标。后面的服务端端到端耗时包括排队与实际解析，可解释为什么用户更快拿到回执。实测采用短视频和本地模拟转写；长视频同步超过 60 秒仍是待验证项。[逐请求基准报告](evidence/parse-benchmark-2026-11-30.json)

## 本地基准（2026-11-30）

以下数据来自本地模拟转写模式（`VT_PARSE_PROVIDER=mock`）。使用同一台机器、同一批已上传 MP4 和同一个解析器。5 个样本预热，正式样本为 100 份新内容，两组分别使用独立解析版本，客户端并发为 1。两种样例交替出现，MP4 尾部追加无内容含义的 `free` box 以获得唯一 MD5。视频轨、音轨和镜头数量保持一致。逐个核对任务达到 `SUCCEEDED`，分别报告客户端往返和数据库记录的排队、完成耗时。

| 执行方式 | 完成数 | HTTP p50 | HTTP p95 | 排队 p95 | 端到端 p95 | 错误率 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 同步基准（返回结果） | 100/100 | 139.22 ms | 433.94 ms | 25 ms | 405 ms | 0% |
| RocketMQ（返回任务 ID） | 100/100 | 26.35 ms | 33.58 ms | 428 ms | 559 ms | 0% |

## 复现本地 mock 基准

1. 按 [README](../README.md) 准备独立的本地测试栈并构建最新 JAR。以下双实例验收会创建测试记录、发送重复消息，并短暂切换模拟服务响应。两个应用应连接同一个测试 MySQL、MinIO、Redis、RocketMQ 和模拟转写服务，使用相同解析版本。
2. 在各终端导出测试 `.env` 中的配置。运行 `docker compose up -d --wait`，再独立启动 `python3 scripts/mock-transcription.py --port 19092`。分别用下面两条 Java 命令启动两个实例。额外验收接口由 `videotrace.parse.benchmark` 开启，日常启动默认关闭。

```sh
VT_PARSE_PROVIDER=mock java -jar server/target/videotrace.jar --server.port=19090 --videotrace.parse.benchmark=true
VT_PARSE_PROVIDER=mock java -jar server/target/videotrace.jar --server.port=19091 --videotrace.parse.benchmark=true
```

3. 生成样例后顺序运行验收和压测。第二个脚本的突发任务全部完成后再开始计时。每次压测都会保留测试视频、帧和任务记录。

```sh
python3 scripts/make-parse-fixtures.py /tmp/videotrace-fixtures
python3 scripts/verify-parse.py --base-url http://127.0.0.1:19090 --peer-url http://127.0.0.1:19091 --fixtures /tmp/videotrace-fixtures
python3 scripts/verify-parse-admission.py --base-url http://127.0.0.1:19090 --video /tmp/videotrace-fixtures/still-silent.mp4
python3 scripts/benchmark-parse.py --base-url http://127.0.0.1:19090 \
  --video /tmp/videotrace-fixtures/cuts-audio.mp4 --video /tmp/videotrace-fixtures/still-silent.mp4 \
  --samples 100 --warmup 5 --concurrency 1 --poll 0.05 --output /tmp/videotrace-benchmark.json
```

完整 Java 回归使用测试环境的 `VT_PARSE_FIXTURES`、`VT_FFMPEG`、`VT_FFPROBE`，以及 `VT_TEST_REDIS_PORT`、`VT_TEST_REDIS_PASSWORD`。Redis 对照测试使用独立实例的 DB 14 和 15。原 mock 基准验收时后端 15 项、前端 17 项通过，并通过既有真实上传集成脚本。

4. 验证 Broker 中断时，先在测试网页上传一份尚未解析的视频，执行 `docker compose stop broker` 后点击“开始解析”，记下仍可查询的排队任务 ID。运行 `docker compose start broker`，用同一 ID 查询至成功。测试版本切换时保留能消费旧版本的实例，待旧版 `QUEUED`、`RUNNING` 和待投递任务排空后再下线。新版对同一媒体生成独立任务，旧结果仍可按任务 ID 读取。

## 下一阶段

本轮实现依据[时间轴 + 大纲 + 三步检索实施单](timeline-architecture-review.md)。方案主张先用 ASR-only timeline 跑通三步在线，检索采用 BGE-M3 + Qdrant 的 dense 与 Lucene BM25 混合 RAG，legacy 报告冻结保留，不按“全量重写”执行。

| 待开发或待验证 | 完成条件 |
| --- | --- |
| 长视频真实内容质量 | 在已有分段报告能力上，选择一段有明确台词与屏幕文字的长视频，人工核对片尾 OCR、ASR、Critic 的判断，以及全片概览对各段的覆盖和供应商费用。 |
| 长视频同步基准 | 固定一组有代表性的长视频、编码参数与机器配置，保留实际同步耗时和新任务提交 p95，再决定简历数字。 |
| DeepSeek 内容质量与双路性能 | 用有已知台词、字幕与切镜的视频逐条核对 ASR、OCR、支撑报告的原始证据与用量，再用无声视频验证仅凭视觉证据生成的报告。固定识别负载和并发度，分别记录串行、并行的两路与汇合耗时。 |
| 单视频 RAG 与 ReAct 问答 | 会话固定解析版本。首轮由后端检索并把材料交给模型，已有证据足够就直接作答，缺证据时由模型选工具补查。分别验证一次检索答完、跨来源补查和跨轮指代，用更多视频复验章节路由对跨章题的影响。[工具、记忆与 RAG](video-agent-design.md) |
