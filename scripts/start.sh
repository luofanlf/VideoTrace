#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
./scripts/init-env.sh
set -a
source .env
set +a
export VT_FFMPEG="${VT_FFMPEG:-ffmpeg}" VT_FFPROBE="${VT_FFPROBE:-ffprobe}"
if ! command -v "$VT_FFMPEG" >/dev/null || ! command -v "$VT_FFPROBE" >/dev/null; then
  echo '视频解析需要 FFmpeg 和 ffprobe。请安装后加入 PATH，或在 .env 配置 VT_FFMPEG、VT_FFPROBE 的可执行文件路径并重启。文件上传仍可使用。' >&2
fi
docker compose up -d --wait mysql redis minio
if ! docker compose up -d broker; then
  echo '消息队列暂未启动。解析请求会保存在 MySQL，可在恢复后运行 docker compose up -d broker。' >&2
fi
# The local MinIO image also runs in a scratch container, without curl inside.
for attempt in {1..30}; do
  if curl --silent --fail --max-time 2 "http://127.0.0.1:${VT_MINIO_PORT:-19000}/minio/health/ready" >/dev/null; then
    break
  fi
  if [[ "$attempt" = 30 ]]; then
    echo 'MinIO 暂未就绪，请检查 docker compose logs minio。' >&2
    exit 1
  fi
  sleep 1
done
if [[ ! -f server/target/videotrace.jar ]]; then ./scripts/build.sh; fi
if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
fi
echo "VideoTrace → http://127.0.0.1:${VT_PORT:-19090}"
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar server/target/videotrace.jar
