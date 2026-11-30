# 在本机运行官方 BGE-M3

VideoTrace 可以直接使用 BAAI 发布的权重，通过本机 HTTP 接口生成 1024 维向量。下述命令从仓库根目录运行，使用 Python 3.11 的独立虚拟环境。首次下载约 2.3 GB。服务启动后先校验模型文件的 SHA-256，再离线加载模型，自动选择 CUDA、Apple MPS 或 CPU。[官方模型和固定版本](https://huggingface.co/BAAI/bge-m3/tree/5617a9f61b028005a4858fdac845db406aefb181)

```sh
python3.11 -m venv .local/bge-venv
.local/bge-venv/bin/python -m pip install 'torch==2.7.1' 'transformers==5.16.1'
.local/bge-venv/bin/hf download BAAI/bge-m3 \
  --revision 5617a9f61b028005a4858fdac845db406aefb181 \
  --local-dir .local/bge-m3 \
  config.json tokenizer_config.json special_tokens_map.json sentencepiece.bpe.model tokenizer.json pytorch_model.bin 1_Pooling/config.json
.local/bge-venv/bin/python scripts/serve-bge-m3.py --model-dir .local/bge-m3
```

在另一个终端执行 `curl -fsS http://127.0.0.1:19434/health`，确认返回固定版本、运行设备及 `dimension: 1024`。如果 19434 已被占用，启动时用 `--port` 指定空闲端口，并同步更改下方地址。

在 VideoTrace 的 `.env` 设置以下变量，然后启动 Qdrant 和应用。已在运行的应用需要重启以载入配置。向量索引和查询使用同一个模型版本。

```dotenv
VT_PARSE_PIPELINE=timeline
VT_EMBEDDING_BASE_URL=http://127.0.0.1:19434/v1
VT_EMBEDDING_MODEL=bge-m3
VT_EMBEDDING_DIM=1024
VT_EMBEDDING_REVISION=5617a9f61b028005a4858fdac845db406aefb181
```

```sh
docker compose --profile retrieval up -d qdrant
./scripts/start.sh
```

按 Ctrl+C 可停止推理服务。保留 `.local/bge-m3` 即可复用权重。查询端点使用 OpenAI 兼容的 `POST /v1/embeddings`，接受一个字符串或一批字符串，按输入顺序返回归一化的 CLS 向量。
