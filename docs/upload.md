# VideoTrace 分片上传与断点恢复

VideoTrace 是本地单用户服务。浏览器用整文件 MD5 作为 `identifier` 查询上传记录。同一份内容改名后仍能续传或命中同一个 `mediaId`。同名文件的内容发生变化时，浏览器会重新计算摘要，按新的摘要查询。

## 一次上传如何完成

| 步骤 | 请求与响应 | 客户端如何处理 |
| --- | --- | --- |
| 计算摘要 | Web Worker 按 5 MiB 顺序读取，单次遍历得到整文件 MD5 和各片 MD5 | 接受非空文件，最多 410 片（2,050 MiB）。先完成本地读取，再发起查询 |
| 查询或创建会话 | `POST /api/upload/check`，JSON 含 `identifier`、`filename`、`totalSize`（字节）、`totalChunks` | `NEW` 从头上传。`UPLOADING` 跳过 `uploadedChunks` 中的编号。`COMPLETED` 直接读取 `mediaId` 并结束 |
| 上传缺片 | `POST /api/upload/chunk`，multipart 字段为 `identifier`、`chunkNumber`、`chunkMd5`、`file`。成功返回 HTTP 204，响应体为空 | 编号从 0 开始，最多 3 片并发。尾片按实际剩余字节发送。每次成功响应后才增加已确认字节数 |
| 合并 | `POST /api/upload/merge`，JSON 只含 `identifier`。成功返回 `status: "COMPLETED"`、空的 `uploadedChunks` 和 `mediaId` | 缺片全部确认后调用。即使查询发现所有片都已收到，只要状态仍为 `UPLOADING`，也要调用合并才能得到媒体 ID |

例如一个 11 MiB 文件有三片，大小依次为 5、5、1 MiB。恢复时若 `check` 返回 `uploadedChunks: [0, 2]`，页面先显示已确认 6 MiB，只传编号 1，再请求合并。上传进度达到 100% 时，服务端可能还在校验最终对象。

## 哪些失败会自动重试

每个请求最多发送 **3 次（首次加 2 次重试）**，两次等待依次为 **300 ms、600 ms**。分片重试复用原编号、字节和摘要。以下策略来自浏览器的 [upload.js](../client/src/upload.js)。

| 场景 | 自动处理 | 次数用尽或直接报错后 |
| --- | --- | --- |
| 任一接口遇到网络错误（`fetch` 抛出 `TypeError`）、HTTP 408、429 或 5xx | 重发当前请求 | 网络或服务恢复后点“继续上传”，从 `check` 核对进度 |
| `chunk` 返回 422（分片摘要不符） | 重发该片，仍受 3 次总上限约束 | 本轮停止，其他在途上传会被取消。继续时以服务端已确认集合为准 |
| `merge` 返回 423（同一摘要正在合并）或响应因断网丢失 | 重发 `merge`；已有完成记录时返回原 `mediaId` | 点“继续上传”重新查询。前一次合并可能已经成功 |
| `merge` 返回 422（整文件摘要不符） | 结束本轮。服务端删除校验失败的成品、清空全部分片索引并尝试清理临时片 | 点“继续上传”，重新查询后全量传片 |
| 409（如会话过期、缺片、同摘要大小冲突）、400（参数无效）、413（请求超限） | 直接结束本轮 | 过期或缺片先查 `check`。大小冲突、参数或请求大小错误须先查明原因 |

**暂停与刷新。** 点击“暂停”会中止当前浏览器的请求、退避计时或摘要 Worker。已到达服务端的请求仍可能完成。同一页面点“继续上传”会复用已算完的摘要，若暂停发生在计算途中则从头计算。刷新后要重新选择文件、重新计算摘要。续传依赖服务端返回的编号集合，浏览器只在内存中保留文件和摘要。断网并耗尽重试后，由用户恢复上传。

## 进度存在哪里

以下 `{md5}` 表示带花括号的整文件摘要，例如 Redis 会话前缀为 `videotrace:upload:{<32 位摘要>}`。

| 位置 | 保存内容 | 保留与恢复行为 |
| --- | --- | --- |
| Redis `videotrace:upload:{md5}` 和同前缀的 `:parts` | 会话 Hash（首次登记的文件名、字节数、片数）和已收编号 Set | 查询未完成会话或成功登记分片时续期 24 小时。会话过期后重新查询会开启空进度，即使 MinIO 仍留有临时片 |
| MinIO `chunks/<md5>/<编号>` | 通过编号、预期长度及分片 MD5 校验的字节 | 先写对象，再用 Redis Lua 登记编号。写对象后若登记失败，按原编号重传会覆盖同一对象。合并成功后尝试批量删除，`chunks/` 另设 7 天过期规则 |
| MinIO `videos/<md5>` | 按编号调用 `composeObject` 得到的完整对象 | 服务端流式回读并计算整文件 MD5，校验通过才登记媒体记录 |
| MySQL `media_file` 和 Redis 同会话前缀的 `:completed` | MySQL 保存完成记录，Redis 缓存 `mediaId:totalSize` 一天 | 查询优先读缓存，未命中时查 MySQL 并回填。数据库的 `identifier` 唯一键保证重复登记沿用原记录 |

**并发合并。** 同一摘要的分片写入共享 Redisson 读锁，`check` 与实际合并持写锁。合并先用有效期 10 分钟的 Redis `SET NX` 抢占 `videotrace:merge:{md5}`。抢占失败会查 MySQL，有完成记录就返回，否则返回 423。拿到写锁后再次查 MySQL，再核对分片数、合并和校验。这使丢失合并响应的客户端可以安全重发请求。写入数据库后才缓存回执、清理临时状态。各存储之间分步提交，清理失败可能留下临时数据。

**缺片排查。** 若 Redis 中已收数量不足，`merge` 返回 409 并保留现有编号，下一次只补差集。若编号齐全但 MinIO 返回 `NoSuchKey`，服务会清空整个编号集合并返回 409，下一次从空进度开始。可结合响应的 `message` 判断两种情况。

## 修改后如何验证

在项目根目录执行（首次安装前端依赖时先运行 `npm --prefix client ci`）：

```sh
npm --prefix client test
```

前端测试使用模拟的 HTTP 响应，覆盖摘要与分片边界、并发上限、跳过不连续编号、暂停、分片 422、合并 423、合并回执丢失及整文件 422 停止重试。[前端测试](../client/test/upload.test.js)

真实存储联调可在独立的本地测试实例启动后运行以下命令。脚本会留下两份随机测试文件对应的成品对象和媒体记录。它通过 HTTP 验证乱序与重复分片、缺片拒绝合并、并发合并返回同一媒体 ID、改名秒传及整文件校验失败后的恢复。[集成验证脚本](../scripts/verify-upload.py)

```sh
python3 scripts/verify-upload.py --base-url http://127.0.0.1:19090
```

若改动分片大小或数量上限，需同步核对前端切片、服务端校验、multipart 请求限制和集成脚本的数据构造。源码入口为 [文件摘要](../client/src/hash.js)、[页面状态](../client/src/App.vue)、[HTTP 接口](../server/src/main/java/com/videotrace/upload/UploadController.java)、[上传会话与合并](../server/src/main/java/com/videotrace/upload/UploadService.java)、[对象读写](../server/src/main/java/com/videotrace/upload/UploadObjects.java) 和 [请求大小配置](../server/src/main/resources/application.properties)。
