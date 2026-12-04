# 复现字幕时间轴导入

使用 Python 3.9+、Docker Compose 和已完成 VideoTrace V1–V5 迁移的独立 MySQL 8.0.16+ 实例。Compose 项目的服务名为 `mysql`，服务容器内通过 `MYSQL_PASSWORD` 提供数据库用户 `videotrace` 的密码。为临时 MySQL、Redis、MinIO 和 Qdrant 配置独立卷及本机端口。评测 API 绑定回环地址，开启 `VT_PARSE_PIPELINE=timeline` 和 `VT_QA_DEBUG=true`。检索评测可以使用空的聊天密钥。

## 检查语料

从固定提交下载原始繁体字幕，将文件路径设为 `SRT_PATH`。将随评测提供的冻结章节路径设为 `CHAPTERS_PATH`，指定本机语料输出目录 `CORPUS_DIR`。保留字幕原始字节和换行，以便校验与本次实验使用的输入一致。[固定版本字幕](https://raw.githubusercontent.com/SHENGHUNGYU/Hung-yi-Lee-ML-2021-AI-Notes/e042f29a264886393f283c57f0a804e20b75a59e/captions/%E3%80%90%E6%A9%9F%E5%99%A8%E5%AD%B8%E7%BF%922021%E3%80%91Transformer%20%28%E4%B8%8A%29.srt)

```sh
python3 prepare_corpus.py --srt "$SRT_PATH" --chapters "$CHAPTERS_PATH" --out-dir "$CORPUS_DIR"
```

脚本需要 ICU 的 `uconv`。若该程序未加入 PATH，可用 `--uconv /path/to/uconv` 指定可执行文件。脚本保留 884 条字幕原始时间及编号，统一转成简体中文，再按每条字幕开始时间归入 30 秒窗口。它核对原始 SRT 和三个输出文件的 SHA-256。随后运行导入器的只读检查。

```sh
python3 import_frozen_captions.py --source-dir "$CORPUS_DIR"
```

应输出 884 个原始字幕条目、66 行时间轴和 3 章，SHA-256 为 `0a721cd8e92e616b76d73707c605adbc7a30cc00231fd5fe0e9c7b94d9547dff`。此步只检查输入。

## 导入与建索引

用独立项目名和目录启动测试 Compose，再将两者传给导入器。下面的变量 `STACK_DIR` 指向该临时环境的 Compose 目录，`APP_URL` 指向连接同一数据库的本地 VideoTrace 服务。

```sh
python3 import_frozen_captions.py --source-dir "$CORPUS_DIR" \
  --compose-dir "$STACK_DIR" --project-name vt-rag-eval-course
```

导入器在一个事务内检查 `media_file` 和 `parse_task` 均为空，写入字幕及来源、章节、时间轴和已完成的评测任务。重复运行会拒绝写入。视频对象只保留样本标识，此数据用于文本检索，原始字幕区间保存在 `parse_evidence`，全部 66 行的顺序、文字、时间窗和来源取自冻结输入；导入过程跳过上传、ASR、抽帧和大纲生成。

用导入结果中的 `taskId` 设置 `TASK_ID`。应用可自动发现待建任务，也支持主动请求索引。

```sh
curl --fail -X POST "$APP_URL/api/parse-tasks/$TASK_ID/reindex"
curl --fail "$APP_URL/api/parse-tasks/$TASK_ID/index"
```

等状态变成 `READY` 后再运行四组检索。原始运行使用 1024 维 BGE-M3，修订号为 `5617a9f61b028005a4858fdac845db406aefb181`，Qdrant 使用 Cosine 距离，集合共有 69 个点。线上阈值和 BM25 参数沿用项目默认值。

## Phase A 答案评测的画面输入

对照两种上下文时，让两个应用读取同一份专用数据库和对象存储。先按上面的步骤将冻结字幕导入独立的 `vt-rag-eval-memory-*` Compose 项目，再提供已获授权的本机原帧。元数据中的 SHA-256 标识第 139 秒的 PNG。项目名、样本标识、解析版本、任务代次和覆盖 139 秒的时间窗都在写入时核对。[样本来源与原帧校验值](../source.json)

```sh
python3 attach_frozen_frame.py --frame "$FRAME_139_PNG" \
  --compose-dir "$STACK_DIR" --project-name vt-rag-eval-memory-a --task-id "$TASK_ID"
```

脚本使用 Pillow 和支持 `--aws-sigv4` 的 curl。由 Compose 的 `minio` 服务确定回环地址与访问凭据，目标为应用初始化的 `videotrace` 桶。原图以 JPEG 质量 95、4:4:4 色度采样转换并回读校验，再用一个数据库事务将帧加入任务快照、`parse_evidence` 和覆盖该时刻的 `parse_timeline.src`。同一张 JPEG 可重复挂接。原字幕、行号、检索文字和章节保持原口径，模型看到的图片不带颜色答案标注。

本次使用 Pillow 11.2.1，输出 JPEG 为 33,050 字节，SHA-256 为 `dc9c1c05376af7c72e734d473f264969876370a029e718ba8d103324e01069fa`。`F0` 对应帧编号 0、时间 139 秒、证据行 4（120–150 秒）。可在每个应用上获取 `GET /api/parse-tasks/{taskId}/frames/0` 核对内容和 MIME，并用 `GET /api/parse-tasks/{taskId}/timeline` 核对行的来源。本地原图与 JPEG 保存在评测环境中。

## 四组评分

将 `VT_REPO` 设置为 VideoTrace 仓库根目录，`EVAL_DIR` 指向包含 `questions.jsonl` 的本评测目录。固定的模型下载和启动方法见仓库 `docs/local-bge-m3.md`。本次在索引端使用 `VT_EMBEDDING_BATCH_SIZE=4`，索引和查询的 `VT_EMBEDDING_REVISION` 相同。

```sh
python3 "$VT_REPO/scripts/eval-timeline.py" --base-url "$APP_URL" --task-id "$TASK_ID" \
  --questions "$EVAL_DIR/questions.jsonl" --source-label "BAAI/bge-m3 5617a9f / NTU Transformer" \
  --output "$CORPUS_DIR/replay.json"
```

首轮的 `results.json` 保留四组原始排名、扩邻居后的材料和每题评分。可按 `id` 验证 `pairedMeans`、每题 `ranked` 与 `context`。跨设备浮点实现和依赖版本可能影响边缘名次。第二轮的 `trace.json` 另含各通道的行号和服务内耗时。
