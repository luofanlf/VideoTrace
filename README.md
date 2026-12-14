# VideoTrace

VideoTrace 是本地单用户的文件上传与视频解析服务。浏览器按 5 MiB 分片上传，支持暂停、刷新后续传及相同内容秒传。上传完成后点击“开始解析”，后台并行处理语音与画面，按视频时间组织转写、关键帧和屏幕文字，生成带时间引用的中文报告。[开发清单与验收记录](docs/development-backlog.md) · [面试技术笔记](docs/interview/technical-notes.md) · [面试复习包](docs/interview/README.md)

## 本地启动

准备 JDK 21、Node.js 22、Docker Compose、Python 3、OpenSSL 和 curl。视频解析还需要支持 `-fps_mode` 的 FFmpeg（建议 6 或以上）和 ffprobe。确认以下两个命令都能执行。若工具不在 PATH，可在项目根目录的 `.env` 中设置 `VT_FFMPEG` 和 `VT_FFPROBE` 为可执行文件的绝对路径。

```sh
ffmpeg -version
ffprobe -version
```

在项目根目录运行 `./scripts/init-env.sh` 生成权限为 `0600` 的本地 `.env`，保留其中的存储凭据。在该文件内添加 `DEEPSEEK_API_KEY=你的实际密钥`，再运行下面的命令。已经启动的应用需重启才能读取新配置。密钥仅供后端使用。`.env` 已被 Git 忽略。默认解析服务为 `deepseek`，如需离线演示，在同一文件设置 `VT_PARSE_PROVIDER=mock`。

```sh
./scripts/start.sh
```

启动脚本拉起 MySQL、Redis、MinIO、RocketMQ NameServer 和 Broker，再启动 Spring Boot 应用。使用本地模拟转写时，脚本会一并启动模拟服务。缺少 JAR 时脚本会构建前后端。已有旧 JAR 或改动源码后，请先执行 `./scripts/build.sh` 更新，再重启应用。构建使用本机 Maven 或项目内的 Maven Wrapper。按 Ctrl+C 停止应用和随附的模拟服务，`docker compose stop` 停止基础设施并保留数据卷。[打开 VideoTrace 网页](http://127.0.0.1:19090)

| 本机服务 | 默认端口 | 可在 `.env` 中设置 |
| --- | --- | --- |
| 网页与 API | 19090 | `VT_PORT` |
| MySQL、Redis | 13317、16389 | `VT_MYSQL_PORT`、`VT_REDIS_PORT` |
| MinIO API、控制台 | 19000、19001 | `VT_MINIO_PORT`、`VT_MINIO_CONSOLE_PORT` |
| RocketMQ NameServer | 29876 | `VT_MQ_NAMESRV_PORT` |
| RocketMQ Broker、VIP 端口 | 11911、11909 | 见 [Broker 配置](rocketmq/broker.conf) 和 [Compose](compose.yaml) |
| 本地模拟转写服务（mock 模式） | 19092 | `VT_MOCK_PORT` |

## 启用时间轴问答

默认使用 legacy 报告。要启用问答，在本地 `.env` 配置 `VT_PARSE_PIPELINE=timeline`、`VT_PARSE_PROVIDER=deepseek` 和已获授权的模型凭据。timeline 使用原始语音分段时间，生成大纲和可回查的证据行。普通问题先选章，再融合关键词与向量结果。全片总结和识别为跨章综合的提问直接在全片做混合检索。`47:00 讲了什么` 这类明确给出时刻的提问优先查时间轴。

使用本地向量模型时，从项目根目录运行：

```sh
docker compose --profile retrieval --profile embedding up -d qdrant ollama
docker compose exec ollama ollama pull bge-m3
./scripts/build.sh
./scripts/start.sh
```

Qdrant 默认绑定回环端口 16333。Ollama 默认在 11434 提供 1024 维 BGE-M3 向量；也可将 `VT_EMBEDDING_BASE_URL`、`VT_EMBEDDING_MODEL`、`VT_EMBEDDING_DIM` 指向自己的兼容服务。模型标签指向新权重时同步修改 `VT_EMBEDDING_REVISION`。修改容器映射端口时同步设置 `VT_QDRANT_URL` 或 `VT_EMBEDDING_BASE_URL`。

若要在本机用 PyTorch 直接加载官方固定版本权重，可使用仓库的推理脚本。[本机 BGE-M3 启动与配置](docs/local-bge-m3.md)

成功的 timeline 任务在页面显示「视频大纲」和「视频问答」。向量服务暂不可用时仍可按时间或关键词提问；恢复后可在页面重建索引。真实语音、模型费用和长视频质量按[实施单](docs/timeline-architecture-review.md)验收。四组排名对照使用调试配置 `VT_QA_DEBUG=true` 和[评测脚本](scripts/eval-timeline.py)。

Agent 编排默认关闭。设置 `VT_QA_AGENT=true` 后，timeline 的视频问答分支使用有界 ReAct：模型每轮从 `search`、`read_range`、`read_chapter`、`read_frames` 中选一个，最多 3 轮、3 次工具、2 张原帧、20 秒；服务端校验工具参数和引用，任一步失败回退现有 one-shot。`/ask` 响应新增 `agent`（状态、轮数、工具次数和步骤），页面在助手回答下显示默认折叠的“调查过程”，刷新后可从历史恢复。

## 上传和查看解析结果

解析成功后，原片保留 24 小时，帧、转写、索引和问答保留 30 天。升级已有数据时按原解析成功时间计算。原片过期后仍可查看保留期内的结果；重新选择同一视频可补传并保留原媒体 ID。

1. 在“上传视频”中选择导入方式。两种方式的单文件上限均为 2,050 MiB，相同内容复用媒体 ID。
   - **本地文件**支持拖放、暂停和续传。刷新后重新选择原文件即可补缺片。[上传协议、重试条件和断点恢复](docs/upload.md)
   - **视频链接**支持已获授权的 B 站普通视频播放页（BV、av、`b23.tv` 分享短链）和公网 HTTP/HTTPS 文件直链（标准端口，可带签名参数）。粘贴后点击“开始导入”。B 站视频使用免登录可用的音视频轨道，优先选择 720p。多 P 视频默认只导入第一 P，指定分 P 时保留链接中的 `?p=13` 等参数。每个实例同时导入一个链接，等待期间请保持页面打开。中断后可先查看“最近上传”，缺失时重新导入。
2. 点击“开始解析”。页面显示任务 ID，后台从 MinIO 读取原视频，用 ffprobe 探测时长和轨道，然后分别提交音频和画面两路任务。关闭页面后解析继续执行，重新选择相同内容可查回当前版本的任务。
3. DeepSeek 模式默认按 120 秒规划连续窗口，尾窗截止到视频实际时长。每窗提取音轨并以不超过 30 秒的 WAV 片段提交 ASR。无音轨时跳过 ASR。画面支路逐窗提取首个可解码画面和镜头变化帧，每窗默认最多 12 张；OCR 按全片帧序每批识别至多 4 张。ASR 区间、帧时刻和 OCR 引用均使用原视频时间。
4. 页面展示全片概览和章节目录，展开一章可查看摘要、要点及对应的原图、屏幕文字或转写。每窗对应一章。Spring AI 调用 DeepSeek 撰写章节，再把草稿和同批材料交给 Critic 审阅；拒绝后最多修订一次并重审。全部完成后分组汇总各章，发布概览。每章最多取 12 张图、24 条 OCR、160 段转写，每条文字取前 512 个字符。mock 保留本地单时间轴和模拟转写。[工作流设计](docs/video-agent-design.md) · [面试技术笔记](docs/interview/technical-notes.md)

B 站导入需要 yt-dlp 和项目已有的 FFmpeg、ffprobe。新环境可在仓库根目录执行 `python3 -m venv .local/bili-env` 和 `.local/bili-env/bin/python -m pip install yt-dlp` 后重启。服务优先使用 `VT_YT_DLP` 指定的可执行文件，其次查找 `.local/bili-env/bin/yt-dlp` 和系统 PATH。可用[项目样例课程第 13 分 P](https://www.bilibili.com/video/BV1JA411c7VT/?p=13)验证。

已在旧版解析过的视频，刷新页面后重新选择原文件即可命中秒传。点击“开始解析”会为当前版本建立新任务并调用识别、撰写与审阅服务。旧报告仍可用原任务 ID 查询。

页面会保留失败原因。若遇到任务 7 同类错误，即旧版拒绝了含正确画面编号的单帧 OCR 响应，可用同一解析版本启动修复后的服务，刷新页面并重新选择原文件。页面显示“继续解析”时，点击即可沿用原任务 ID。后台再次运行本地 FFmpeg，复用 MySQL 中已保存的 ASR、OCR 响应，后续报告步骤照常调用模型。其他失败按页面原因排查。更改解析版本会创建独立任务，新旧版本使用各自的 MQ 主题与消费组。

### 解析接口

| 请求 | 行为 |
| --- | --- |
| `GET /api/parse-config` | 返回当前 `provider` 和凭据配置状态 `configured`。 |
| `POST /api/media/{mediaId}/parse` | 接收已上传媒体 ID。同一事务写入新任务与待投递记录，返回 HTTP 202 及 `taskId`、`status`。同一内容、同一解析版本复用已有任务。新任务入口限流时返回 429。DeepSeek 缺少密钥且无可复用任务时返回 503，建任务和调用服务的次数均为零。 |
| `GET /api/media/{mediaId}/parse` | 查找当前解析版本的任务。未提交时返回 204。 |
| `POST /api/parse-tasks/{taskId}/resume` | 继续当前版本的可恢复任务，沿用原任务 ID 和已成功的步骤。timeline 可为失败步骤重新授予额度，legacy 沿用单帧 OCR 恢复条件。 |
| `GET /api/parse-tasks/{taskId}` | 成功任务的 `timeline.report` 含概览，`timeline.context.evidence` 包含按时间排序的证据，`timeline.chapterCount` 表示章节数。旧版任务仍可按 ID 查回。 |
| `GET /api/parse-tasks/{taskId}/timeline` | 读取已发布的 timeline 行、原始时间和证据编号。 |
| `POST /api/parse-tasks/{taskId}/ask` | 请求体 `{"question":"00:47 讲了什么？"}`，返回回答、引用区间和可选的帧链接；开启 `VT_QA_AGENT` 时另含 `agent` 调查步骤。 |
| `GET /api/parse-tasks/{taskId}/index`、`POST /api/parse-tasks/{taskId}/reindex` | 查询或重建当前版本的派生索引。 |
| `GET /api/parse-tasks/{taskId}/chapters` | 读取该任务的章节目录，编号从 0 开始。旧报告的目录为空。 |
| `GET /api/parse-tasks/{taskId}/chapters/{index}` | 读取指定章的标题、摘要、时段和带证据编号的要点。 |
| `GET /api/parse-tasks/{taskId}/frames/{index}` | 按已发布结果中从零开始的编号读取 JPEG。客户端可直接使用 `timeline.frames[].url`。 |

后台从 MySQL 待投递记录发送 RocketMQ 消息，按服务端校验的整文件 MD5 和解析版本复用任务。消费者获取 Redisson 锁并复查终态，按执行代次写入结果。MySQL 分行保存章节、要点和证据，任务快照保留概览和帧引用。发布结果与任务成功状态同事务提交，JPEG 保存在 MinIO。每次实际外呼（包括重试）都从全局 Redis 令牌桶取令牌。DeepSeek 的 ASR、OCR、章节初稿、审阅、修订和概览各自记录成功响应，每个步骤最多尝试 3 次。网络错误、408、429 与 5xx 按 1 秒、2 秒加抖动退避并遵循 `Retry-After`。MySQL 记录尝试次数、重试等待和成功响应。重投后复用已持久化的成功步骤，其余步骤沿用剩余次数。

### 解析服务配置

| 配置 | 默认值与用途 |
| --- | --- |
| `VT_PARSE_PROVIDER`、`DEEPSEEK_API_KEY` | 默认 `deepseek`，云端解析需配置密钥。设为 `mock` 可使用本地模拟转写，适用于压测和故障演练。 |
| `VT_PARSE_VERSION` | 默认采样配置下 DeepSeek 版本为 `ds-<修订名>-chap3`，默认 `ds-scene-v1-chap3`。调整窗口秒数、每窗帧数、场景阈值或最小帧间距会派生 `ds-chap3-<UUID>`，按修订名和采样参数隔离缓存及消息队列。mock 默认沿用 `scene-v1-mock`。 |
| `VT_PARSE_WINDOW_SECONDS`、`VT_PARSE_FRAMES_PER_WINDOW` | DeepSeek 模式默认每窗 120 秒、最多 12 帧。未显式指定每窗帧数时，兼容读取已有的 `VT_PARSE_MAX_FRAMES`；mock 使用原有整片配置。 |
| `VT_PARSE_SCENE_THRESHOLD`、`VT_PARSE_FRAME_INTERVAL_SECONDS` | 默认 0.4 和 2 秒，控制窗内切镜筛选。 |
| `VT_PARSE_TOOL_TIMEOUT_SECONDS` | 单次 FFmpeg 或 ffprobe 进程最长运行 900 秒。 |
| `VT_ASR_URL` | 用于 mock 模式。启动脚本默认提供本地模拟服务，也可设置完整的 `/transcribe` URL 连接独立运行的模拟服务。 |

令牌桶可通过 Spring 属性 `videotrace.parse.submit-capacity`、`videotrace.parse.submit-rate`、`videotrace.parse.asr-capacity`、`videotrace.parse.asr-rate` 调整。新任务入口默认容量 20、每秒补充 10 个，转写、OCR 和报告共用的出站桶默认容量 4、每秒补充 2 个。已有任务直接复用。每个应用实例默认用 2 个消费线程，可通过 `videotrace.parse.workers` 配置。

要单独观察退避行为，在测试项目的 `.env` 中设置 `VT_PARSE_PROVIDER=mock` 和 `VT_ASR_URL=http://127.0.0.1:19093/transcribe`。先在另一个终端启动模拟服务，然后运行启动脚本。下例依次返回 429、503、200，之后持续返回 200。服务接受原始 WAV 请求体，成功响应的 `segments` 包含起止秒数和模拟文本。

```sh
python3 scripts/mock-transcription.py --port 19093 --responses 429,503,200
```

```sh
./scripts/start.sh
```

## 开发与验证

在项目根目录生成视频样例，打开网页上传 `cuts-audio.mp4` 和 `still-silent.mp4`，即可检查切镜与无音轨行为。有声样例的音轨是测试音，核对真实语音识别和报告准确性时请使用一段已知台词、画面有变化的人声视频。下列命令假设 FFmpeg、ffprobe 已在 PATH，自定义路径时需在执行测试的终端导出 `VT_FFMPEG`、`VT_FFPROBE`。

```sh
python3 scripts/make-parse-fixtures.py /tmp/videotrace-fixtures
(cd server && VT_PARSE_FIXTURES=/tmp/videotrace-fixtures ./mvnw -s .mvn/central-settings.xml test)
(cd client && npm ci && npm test)
```

从项目根目录运行 `python3 scripts/verify-upload.py` 可验证真实上传流程，成功后会保留测试媒体对象与记录。解析的双消费者、故障恢复、限流及提交性能验收在独立测试实例中运行，步骤与证据见[开发清单](docs/development-backlog.md)。

前端使用 React 和 Vite。单独开发网页时可在 `client` 中运行 `npm run dev`。Vite 默认监听 `http://127.0.0.1:15173`，API 代理到 19090。

在 `client` 中运行 `npm run test:browser`，可用 Chromium 验证生产页面的上传续传、报告和时间轴问答。测试在本机临时端口提供受控 API，使用独立的上传记录和样例回答。首次运行可用 `npx playwright install chromium` 安装测试浏览器，也可通过 `CHROMIUM_EXECUTABLE` 指定本机 Chrome 路径。
