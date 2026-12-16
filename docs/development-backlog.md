> 2026-12-16：legacy 报告链路（窗口章节、Writer/Critic、OCR、全片概览和报告页面）已移除，项目只保留 timeline 解析与问答。以下历史条目中的报告、OCR 与 mock 验收只作历史记录，链接的已删除代码不再存在。

# VideoTrace 开发清单与验收记录

项目只运行 timeline 解析与问答。timeline 已接入 BGE-M3 兼容 embedding、Qdrant 和 Lucene BM25；真实 BGE-M3 已在一段 32 分 48 秒中文课上完成四组检索对照；冻结字幕上的真实作答与多轮恢复已验收；长视频自动转写质量和供应商费用仍待核对。[实施单](timeline-architecture-review.md)

## 2026-12-16 legacy 报告移除

移除窗口章节、Writer/Critic、离线 OCR、全片概览、报告页面和 mock 解析链路；解析只保留 ASR + 抽帧 + 时间轴 + 批次大纲，问答、索引、会话、工具回查和保留期逻辑不变。

- 后端 261 项全部通过且 0 跳过，覆盖真实 MySQL、Redis、FFmpeg 夹具和轨迹中涉及的发布、恢复、限流与并行检查。
- 前端 27 项单测和 9 个 Chromium 场景通过；Python 评测与评分脚本 14 项通过。
- JAR 以临时端口启动，`GET /api/parse-config` 返回 `{"configured":true}`；历史 timeline 任务仍可按 ID 读取。

## 里程碑

| 交付项 | 状态 | 验收条件与证据 |
| --- | --- | --- |
| 文件分片上传与断点恢复 | 已完成 | 按整文件 MD5 查回进度，仅上传缺片；重复合并返回相同媒体 ID。[上传协议和回归用例](upload.md) |
| 授权视频直链导入 | 受控样片验证通过，待公网联调 | 2026-12-14 用受控响应和真实 MP4 验证 ffprobe 校验，工作台实测拒绝回环地址。待用授权公网直链完成下载、MinIO 回读和 MySQL 登记，再从本地选择同一文件核对媒体 ID。[导入测试](../server/src/test/java/com/videotrace/upload/VideoLinkImporterTest.java) |
| B 站普通视频导入 | BV 播放页、短链和分 P 已实测 | 2026-12-14 在工作台导入 `BV1JA411c7VT?p=13`，用 b23.tv 短链复测，再从本地选择同一 MP4，三次均命中媒体 ID 659。av 链接已覆盖规范化单测，待真实样例验证。[技术笔记](interview/technical-notes.md) |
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

- 检索范围改为全片总结与跨章综合走全片混合，普通问题先选章。冻结的 20 题重跑四组，Q14 从 2/3 到 3/3，16 道可排名题全部拿齐标注时间区间。其余 19 题各自的完整排名和材料均与上轮一致。3 道独立提问另行核对了全片总结、跨章综合与单章概括的分流。题单来自同一堂课，复测仅覆盖检索阶段。[逐题变化与证据](evidence/bge-m3-transformer-zh/routing-v2/report.md)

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

[Agent 记忆计划](agent-memory-plan.md)三阶段已在本机落地。真实单轮答对 18/20，短对话按预期时间窗召回 7/8，13 轮长测最后一轮正确引用首轮事实。9 秒端到端样片通过真实存储、消息队列、索引和本地模型替身检查。[单轮记录](evidence/qa-context-transformer-zh/report.md) · [多轮与摘要记录](evidence/qa-memory-transformer-zh/report.md)

| 待开发或待验证 | 完成条件 |
| --- | --- |
| 长视频真实内容质量 | 在已有分段报告能力上，选择一段有明确台词与屏幕文字的长视频，人工核对片尾 OCR、ASR、Critic 的判断，以及全片概览对各段的覆盖和供应商费用。 |
| 长视频同步基准 | 固定一组有代表性的长视频、编码参数与机器配置，保留实际同步耗时和新任务提交 p95，再决定简历数字。 |
| DeepSeek 内容质量与双路性能 | 用有已知台词、字幕与切镜的视频逐条核对 ASR、OCR、支撑报告的原始证据与用量，再用无声视频验证仅凭视觉证据生成的报告。固定识别负载和并发度，分别记录串行、并行的两路与汇合耗时。 |
| 单视频多轮 RAG 与记忆 | 核心功能已验收。当前证据来自一堂课；更多课程上的追问正确率及视频自动解析质量仍待验证。[Agent 记忆计划](agent-memory-plan.md) |

### 2026-12-01 Agent 记忆回归

最终候选的 Java 153 项全部通过，使用独立 MySQL 8、Redis 和真实媒体夹具，零跳过。前端 27 项单测和 4 项 Chromium 浏览器场景通过，覆盖刷新重选、消息追加、原帧和时间跳转、409 后保留草稿、迟到响应隔离及旧接口。Python 14 项评测与评分测试通过。现有 9 秒端到端样片在包含会话与摘要的版本上再次通过，生成 3 行、1 章，4 种检索模式命中，补帧两次作答，同版本重建未产生新模型调用。[短对话与长会话记录](evidence/qa-memory-transformer-zh/report.md)

### 2026-12-02 工作台与多会话问答

工作台可以从最近 20 个上传记录打开视频。问答页支持新建会话、切换历史和刷新恢复选中记录；回答中的时间与原帧沿用原有证据入口。桌面显示会话侧栏，手机使用会话选择框。前端 27 项单测、6 个使用模拟接口的 Chromium 场景通过，包括同一视频切换会话后返回迟到的回答。真实 MySQL 8 的 19 项会话集成测试通过，覆盖旧默认会话、跨会话隔离和完整历史读取。[浏览器回归](../client/test/browser.cjs) · [会话回归](../server/src/test/java/com/videotrace/parse/ConversationIntegrationTest.java)

### 2026-12-04 Agent M0 脚手架

Bounded ReAct 的 M0 只提供领域脚手架和配置，不改变在线问答路径。方案与后续里程碑见 [ReAct Agent MVP](react-agent-mvp.md)。

- 新增 `server/src/main/java/com/videotrace/parse/agent/`：`AgentTool`、`AgentState`、`AgentBudget`、`AgentStep`，以及 `EvidenceRef`、`TimeRange`、`AgentToolCall`、`AgentToolResult`。默认预算为 3 轮、3 次工具、2 张原帧、20 秒；证据行上限 12，答案上限 2000 字符。预算计数只能通过 `AgentBudget` 的 `start*` / `take*` 方法推进，超限返回 `false` 供编排层回退。
- `V11__qa_agent_run.sql` 创建 `qa_agent_run`，状态覆盖 `RUNNING`、`SUCCEEDED`、`FALLBACK`、`FAILED`，`trace_json` 预留给步骤回放。
- `VT_QA_AGENT`、`VT_QA_AGENT_MAX_ITERATIONS`、`VT_QA_AGENT_MAX_TOOL_CALLS`、`VT_QA_AGENT_MAX_FRAMES`、`VT_QA_AGENT_DEADLINE_SECONDS` 已加入 `application.properties`，默认关闭。
- 本轮未接入 `/ask`：开关关闭时 timeline 问答仍走 `QaService` one-shot。新增 19 项 Agent 单测；后端共 223 项、0 失败，44 项依赖外部 MySQL/Redis/MinIO 的集成测试按环境条件跳过，与 M0 前一致。
- 待验证：在有 MySQL 的环境应用 V11；M1 接入 `AgentOrchestrator` 后，用同一 `/ask` 验证开关开启返回 `agent` trace、关闭保持原响应。

### 2026-12-04 Agent M1 有界循环

`VT_QA_AGENT=true` 且任务为 `timeline` 时，视频问答分支改走 `AgentOrchestrator`；社交、提示解释和 legacy 报告仍走原路径。默认关闭，关闭时 `/ask` 行为不变。

- 模型在 `search`、`read_range`、`read_chapter` 三个只读工具中选择，或直接返回 `final`。`search` 只接受章节或全片，`read_range` 只接受时间区间，`read_chapter` 只读大纲；时间/章节混用会被拒绝。
- 服务端校验工具白名单、参数范围、章节编号、时间区间、引用行号和正文 `[#n]` 一致性；格式或参数不合规允许一次模型修复，之后回退 one-shot。重复工具调用按参数签名识别，直接回退。
- 预算为 3 轮 Plan、3 次工具、2 张原帧（M2 已接 `read_frames`）、20 秒 deadline、4 次模型调用。模型调用在虚拟线程中执行并受剩余 deadline 约束；超时、模型错误、工具错误、引用漂移和预算耗尽都会返回带 `FALLBACK` 步骤的 trace，再由 `ConversationService` 调现有 one-shot。
- `POST /api/parse-tasks/{taskId}/ask` 响应新增 `agent`：状态、轮数、工具次数、耗时和步骤；关闭开关时该字段省略。trace 落库和页面刷新回看已在 M2 完成（见下节）。
- 新增 36 项测试，覆盖两轮检索后作答、上一轮证据直接作答、非法工具、格式修复、重复调用、参数错误、引用修复、预算耗尽、模型不可用、deadline 超时、三个工具和 Spring 注册。
- 2026-12-04 全量回归：启动 OrbStack 后运行 `docker compose up -d mysql redis`，再设置 `VT_TEST_MYSQL_PORT=13317`、`VT_TEST_REDIS_PORT=16389`、`VT_PARSE_FIXTURES="$PWD/.local/fixtures"`、`VT_FFMPEG`、`VT_FFPROBE`，后端 262 项全部通过，0 失败、0 跳过。Flyway 在真实 MySQL 8 上验证了 11 个迁移（含 V11 `qa_agent_run`），`ConversationIntegrationTest` 20 项覆盖会话、摘要和启用 Agent 的 `/ask` 分支。
- 10 道单跳/跨章题与 one-shot 的对照已完成，见下节；`read_frames`、前端调查过程面板和 trace 持久化在 M2 完成，30 题评测已完成（见下节）。

### 2026-12-04 Agent M1 十题对照

使用冻结字幕导入的 32 分钟课程（任务 155，66 行、3 章）跑 10 道文本题：Q01、Q02、Q03、Q05、Q06、Q07、Q08、Q09、Q13、Q14。Agent 每题新建会话，one-shot 走 `/ask-single`，同一 DeepSeek 模型和同一时间轴。

- 严格正确率 **Agent 9/10，one-shot 9/10**；引用有效率两边都是 **10/10**，Agent fallback 为 **0/10**。单跳题 Agent 8/8、one-shot 7/8；跨章题 Agent 1/2、one-shot 2/2。
- Q02 是 Agent 的收益：one-shot 返回“现有材料不足以回答”，Agent 通过检索和相邻行补到了 #8。Q14 是 Agent 的缺口：三轮内拿到乡土剧和编码器/解码器，但最终证据里没有保留 Add & Norm 的 #60，最后只答出三个要点中的两个。
- 首轮 Q06 曾因 `search` 只返回命中行而答成材料不足；给 `search` 补即刻相邻行后，拿回 #32，与 one-shot 一致。证据账本也从“只保留最早 12 行”改为保留旧证据前 4 行、新工具前 3 行和最后 1 行、其余按时间分层抽样，避免第二次检索的行被丢掉。
- 平均 2.1 轮 Plan、1.1 次工具、3.25 秒、p95 5.41 秒；one-shot 平均 1.21 秒、p95 2.03 秒。Agent 模型 token 约为 one-shot 的 **2.23 倍**，略高于 ≤2 倍目标。
- 可复现脚本：[eval-agent.py](../scripts/eval-agent.py)；原始回答、trace、引用核对：[JSON](evidence/agent-mvp/m1-10q-2026-12-04-v2.json)；逐题评分：[review](evidence/agent-mvp/m1-10q-review.json)；[中文报告](evidence/agent-mvp/report.md)。
- 下一步优先在 Plan 状态里加入紧凑章节索引，或允许三次工具后一次 finalization，以补 Q14 的 Add & Norm；同时压缩重复证据，把成本压回 2 倍以内。30 题 A/B/C 已完成；60 题（30 dev + 30 holdout）也已完成，下一步跨视频 holdout。

### 2026-12-04 Agent M2 视觉工具与 trace

- `read_frames` 工具按行号读取当前任务的原帧，最多 2 张、单张 512 KiB；`AgentKnowledgeAdapter` 从 MinIO 取 JPEG，`AgentModelAdapter` 以 Spring AI `Media` 送入 DeepSeek；Plan 提示列出“图 1 对应 [#seq]”，画面细节可支撑对应行号。
- `qa_agent_run` 开始写入 RUNNING，结束后保存状态、轮数、工具次数、token、耗时和 `trace_json`，回答消息保存后回填 `message_id`。历史查询按 message 取最新 trace，助手消息带 `agent`；关闭开关时不写 run。
- AskPanel 在助手消息下增加“调查过程”按钮，默认 `aria-expanded=false`，点击展开；没有自动展开最新回答。展开显示计划、检索/精读/看画面、观察、回答，读区间步骤带时间轴锚点。刷新后从历史恢复，状态回到折叠。
- 任务 155 追加第 139 秒原帧（JPEG SHA-256 `dc9c1c05376af7c72e734d473f264969876370a029e718ba8d103324e01069fa`）。Q16 中 Agent 3 轮、`search` + `read_frames`，回答“蓝色”；参考“浅蓝色”，按严格口径部分正确。one-shot 也抓了 1 张帧，因此单题不能证明 Agent 的视觉收益。
- 回归：后端 264 项、0 失败、0 跳过（真实 MySQL/Redis/fixtures/FFmpeg）；前端单测 27 项、Chromium 8 个场景通过。浏览器场景覆盖默认折叠、点击展开、刷新后回看和 `read_range` 时间跳转。
- 2026-12-04 修复 Agent 重复调用：`read_chapter` 输出同时标 `第N章` 和 0 起 `chapterIndex`；重复签名第一次只记录观察并重规划，第二次才 fallback。新增“一次恢复/二次回退”两个用例，后端总计 264 项。[编排器](../server/src/main/java/com/videotrace/parse/agent/AgentOrchestrator.java) · [章节工具](../server/src/main/java/com/videotrace/parse/agent/tools/ReadChapterTool.java)
- 30 题共享 benchmark 与 A/B/C 已完成：A one-shot 21/30，B/C Agent 25/30；C faithfulness 29/30、幻觉率 3.3%，但正确率对 A 的 +13.3pp 置信区间跨 0，token 2.40 倍、p95 2.5–3.3 倍，跨章/全局未赢。Agent 保留 opt-in，不设默认；60 题（30 dev + 30 holdout）已完成。详见[30 题报告](evidence/qa-benchmark-30/report.md)。

### 2026-12-04 30 题共享 QA benchmark

- 题单：20 道已有 RAG 题 + 10 道新增题，冻结在 `docs/evidence/qa-benchmark-30/questions.jsonl`；30 题、8 个组、SHA-256 `a0e44bfaa48ca237141434af0dfaa3cfbb73d1b5a6ba08ec01577ac15a21a0b3`。
- A 组 existing one-shot RAG；B 组 Bounded ReAct 禁用 `read_frames`；C 组启用 `read_frames`。两个应用共用 task 155、Qdrant/BGE-M3 索引和 DeepSeek `deepseek-flash`；B 通过 `VT_QA_AGENT_FRAMES=false` 在 19091 启动。
- 严格正确率 A 21/30、B 25/30、C 25/30；第二次 judge C 27/30。C 忠实 29/30、幻觉率 3.3%，A/B 忠 27/30；引用三组 30/30，fallback 0/30。
- 配对 A→B/A→C 都是 +13.3pp，bootstrap 95% CI 分别 `[-3.3,+30.0]`、`[-6.7,+33.3]`，McNemar p≈0.29/0.34；30 题只能做方向性判断。C 跨章 1/2（A/B 2/2）、全局 0/2（A 1/2）；C 视觉 1/2（B 0/2，Q16 精确到浅蓝）。
- 成本：B/C token 121,171/126,287，A 52,555（2.31/2.40 倍）；平均延迟 3.28/3.32s，A 1.23s；p95 7.35/5.49s，A 2.20s。超过 ≤2× 预算。
- 结论：Agent 方向性优于 one-shot，但不显著、跨章/全局未赢、成本超预算；**保留 opt-in，不设默认**。下一步跨视频 holdout（PlantVillage 或真实解析新视频），修 Q14/Q15/Q23/Q32/Q52 和提示词成本。[30 题报告](evidence/qa-benchmark-30/report.md)

### 2026-12-04 60 题共享 QA benchmark

- 30 题 dev + 30 题 holdout，同一段 32 分钟课程；holdout 在 30Q 结果落盘后编写，未参与调参，但不是跨视频。题单 SHA-256 `f8167d1bf329a606e7108e0892cf764df76817cb5860dcc0da4fe2335555ef50`。
- holdout 30：A 24/30（80%）、B 28/30（93.3%）、C 27/30（90%）；Faithful A 24、B/C 28；幻觉率 20% vs 6.7%。A→B +13.3pp CI `[+3.3,+26.7]`，McNemar p≈0.125；A→C +10pp，p≈0.25。方向性有，30 题 holdout 不显著。
- 全部 60：A 45/60（75%）、B 53/60（88.3%）、C 52/60（86.7%）；Faithful A 51、B 55、C 57；A→B +13.3pp p≈0.039，但含 dev，不能当作干净泛化。
- 成本：60 题 token A 102,595、B 232,536、C 239,684（2.27/2.34 倍）；平均延迟 A 1.10s、B 2.84s、C 2.94s；p95 A 1.73s、B 5.54s、C 5.36s。fallback B/C 各 2/60。
- 跨章/全局仍输：C 跨章 1/2（A/B 2/2），B/C 全局 0/2（A 1/2）；视觉 C 1/2 vs B 0/2，但不优于 A。
- 检索-only 56 题：HYBRID_ROUTED R@10 0.869、MRR 0.640、nDCG 0.711；HYBRID_GLOBAL R@10 0.914、MRR 0.683；DENSE R@10 0.874、MRR 0.721；BM25 R@10 0.765。P@10 只有 0.11–0.14，主要是最终 12 行上下文含邻行；holdout 的 R@10（0.83–0.90）明显低于 dev（0.91–0.93）。
- 结论不变：Agent 方向性优于 one-shot，尤其在单跳/时序/因果；没有跨视频泛化、成本 >2×、跨章/全局短板。保持 opt-in，不设默认。下一步跨视频 holdout（PlantVillage 或真实解析新视频）和 Q14/Q32/Q52 修复。[60 题报告](evidence/qa-benchmark-60/report.md)

### 下一步：上下文与记忆管理升级

- 规划文档：[context-memory-upgrade.md](context-memory-upgrade.md)。从 D0 观测与 token 基线开始，依次做 D1 token 预算/manifest、D2 L1 证据安全压缩、D3 L2 窗口与摘要、D4 L3 auto-compact、D5 长会话评测与默认决策。
- 原则：不直接把预算改成 128k；先量 token/利用率，再做压缩；已引用证据不丢，压缩失败可回滚；每个小迭代单独测试、提交并 push。
- 当前状态：D0–D5 已完成。D1 校准 `estimatedPromptTokens = 260 + 0.72 × estimatedContextTokens`；D2/D3/D4 分别增加 L1/L2/L3（50%–70%、70%–83%、≥85%，83%–85% 死区），所有级别保留证据 seq/行，异常回滚。20/30/50 轮合成与 live 回归通过，后端 276 项通过。D5 在 2500 token 试点预算下做 60Q on/off：正确 47→45（-3.3pp）、Faithful 50→49、token 1840.6→1701.0（-7.6%）；20/30/50 轮 token 分别 -6.3%/-6.6%/-6.9%，未进入 L3。未达到 ≥30% token 降幅和 ≤2pp 质量损失目标，因此**默认保持 `VT_QA_CONTEXT_L1=false`、预算 16000**，压缩只作 opt-in。产物 [D5 汇总](evidence/qa-benchmark-60/context-d5-2026-12-05.json)。
