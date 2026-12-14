# 01 视频上传与内容级幂等

> **电梯陈述（30 秒）**：浏览器按 5 MiB 分片、3 并发上传，一次遍历同时算出整文件 MD5 和每片 MD5；服务端用 Redis 记录已确认分片、MinIO 合并、合并后再流式重算整文件 MD5 才落库。整文件 MD5 是全局唯一键，所以同一内容永远只有一个 `mediaId`：未传完可续传，传完了直接秒传，原片过期后补传也恢复原 ID。解析侧再用「内容 + 解析版本」唯一键挡住重复任务。

对应简历条目：

> 视频上传与幂等：采用 5MB 分片上传 + Redis 记录分片进度 + MinIO 合并，结合分片/整文件 MD5 校验，支持长视频断点续传与弱网恢复；基于整文件 MD5 + 解析版本唯一键 + Redisson 读写锁 + 消费端复查实现内容级去重与幂等，避免重复解析和计费。

---

## 1. 链路（从选文件到拿到 mediaId）

```
选择文件
  └─ hash.worker.js：单次遍历 → 整文件 MD5 + chunkDigests[]（Web Worker，不卡 UI）
       └─ POST /api/upload/check
            ├─ 已完成且原片可用 → COMPLETED + mediaId（秒传，0 字节）
            └─ NEW / UPLOADING + uploadedChunks[]
                 └─ POST /api/upload/chunk ×N（3 并发，每片最多 3 次）
                      ├─ 服务端重算片 MD5、校验片长
                      ├─ MinIO: chunks/{md5}/{index}
                      └─ Redis: SADD parts + 续期 24 h
                           └─ POST /api/upload/merge
                                ├─ Redis SET NX 合并门票（10 min，防并发合并）
                                ├─ Redisson 写锁（防合并与分片写并发）
                                ├─ 校验 count == scard(parts)
                                ├─ MinIO composeObject → videos/{md5}
                                ├─ 流式重算整文件 MD5（不信任 ETag）
                                ├─ MySQL upsert media_file（唯一键 identifier）
                                ├─ 清理 chunks/、删除 Redis 会话
                                └─ COMPLETED + mediaId
```

### 1.1 `/check`：先查重，再开会话

`UploadService.check()` 做的事，顺序不能换：

1. 校验文件名（≤255、不含 `/` `\`、不含控制字符）、大小（`0 < size ≤ 410 × 5 MiB`）、`totalChunks == ceil(size / 5 MiB)`。
2. 取 `videotrace:upload:{md5}:lock` 的**写锁**。
3. `media.findCompleted(md5)`：MySQL 里已经有这个内容，且原片仍可用（未过期，或有排队/运行中的任务）→ 直接 `COMPLETED`。
4. 否则执行 `OPEN_SESSION` Lua：没有会话就建（`name/size/count`），有会话就校验 size 一致并续期 24 h；新会话会顺手 `DEL` 掉旧的 parts 集合。
5. 返回 `NEW` 或 `UPLOADING`，附带已确认分片列表。

**为什么写锁**：`check` 会读「已完成」并可能重建会话，和 `merge` 的「落库 + 清会话」是竞争关系。写锁把这两个路径串起来，避免「merge 刚写完 MySQL、check 却拿到旧会话」。

### 1.2 `/chunk`：分片落对象存储 + 记账

1. 校验 `0 ≤ index < 410`、非空、`≤ 5 MiB`。
2. **服务端重算分片 MD5**，与客户端上报的 `chunkMd5` 比对，不一致返回 422。
3. 取**读锁**（允许多个分片并发写，但被 merge 的写锁挡住）。
4. 读会话；会话不存在时，如果 MySQL 已完成（迟到的重试）就静默成功，否则 409。
5. 校验 `index < count` 且 `file.size == min(5 MiB, size - index × 5 MiB)` —— 最后一片必须精确。
6. `objects.put()` 写 `chunks/{md5}/{index}`。
7. `RECORD_PART` Lua：会话存在才 `SADD parts`，并把 meta/parts 一起续期到 24 h；返回 0 说明会话刚过期 → 409。

取消、重传同一片都是安全的：`putObject` 覆盖、`SADD` 幂等。

### 1.3 `/merge`：两层并发控制 + 一次完整校验

```java
// 第一层：短门票，快速失败，避免大量请求排队
if (!redis.opsForValue().setIfAbsent(admission, owner, Duration.ofMinutes(10)))
    throw 423 LOCKED;

// 第二层：Redisson 看门狗写锁，真正的执行边界
lock = locks.getReadWriteLock(stateLock(id)).writeLock();
lock.lockInterruptibly();
try {
    stored = retention.retireLocked(id);              // 处理「原片过期后补传」
    if (stored != null && stored.available()) return COMPLETED;
    if (scard(parts) != count) throw 409;             // 缺片
    key = objects.composeAndVerify(id, count, previousKey);
    if (key == null) { 清 parts + 清对象; throw 422; } // 整文件 MD5 不匹配
    media.recordCompletion(...);                       // MySQL 为准
    objects.cleanupParts(...);                         // 最后才清临时数据
} finally { lock.unlock(); }
```

`composeAndVerify` 的关键点：

```java
client.composeObject(...);                       // S3/MinIO 服务端合并
try (InputStream in = client.getObject(...)) {   // 注意：ETag ≠ 整文件 MD5
    if (identifier.equals(DigestUtils.md5DigestAsHex(in))) return key;
}
client.removeObject(...);                         // 不匹配就删掉，绝不落库
```

**为什么合并后还要算一遍**：MinIO multipart 的 ETag 是「各分片 MD5 拼接 + 分片数」，不是整对象 MD5。只有重算才能证明「客户端声明的 identifier」和「实际字节」一致，这是秒传与去重正确性的根。

### 1.4 解析侧的内容级幂等（和上传是两层）

上传解决的是「字节只存一份」，解析解决的是「钱只花一次」：

| 层 | 机制 | 作用 |
| --- | --- | --- |
| 媒体级 | `media_file.UNIQUE(identifier)` | 同一内容一个 `mediaId` |
| 任务级 | `parse_task.UNIQUE(identifier, parse_version)` | 同一内容 + 同一解析版本一个任务 |
| 提交并发 | `SELECT media_file ... FOR UPDATE` + `READ_COMMITTED` 事务 | 两个请求同时提交只建一个任务、一条 outbox |
| 消费并发 | Redisson `videotrace:parse:work:{identifier}:{version}` | 同一视频同一版本只有一个实例在跑 |
| 消费幂等 | 拿锁前后各查一次终态；`generation` 条件写入 | 重复消息不重复执行，旧执行写不进新结果 |

**简历里的「Redisson 读写锁」要讲准**：读写锁保护的是**上传会话状态**（`check`/`merge` 写、`chunk` 读），不是解析去重。解析去重靠的是 MySQL 唯一键 + 行锁 + 消费端的 `RLock` + 状态复查。面试如果被追问「读写锁在解析哪里」，答错会减分。

---

## 2. 数据流转

### 2.1 各环节的载体与字段

| 环节 | 载体 | 关键数据 | 生命周期 |
| --- | --- | --- | --- |
| 浏览器 | 内存 | 一片 5 MiB 的 `ArrayBuffer` + 两个 MD5 | 单次遍历即释放 |
| Redis 会话 | Hash | `name` / `size` / `count` | 24 h，每次 check/chunk 续期 |
| Redis 进度 | Set | `parts = {0,1,3,...}` | 同上，merge 成功后删除 |
| MinIO 分片 | 对象 | `chunks/{md5}/{index}` | 合并后立即删；兜底 lifecycle 7 天 |
| MinIO 源片 | 对象 | `videos/{md5}` | 最近一次解析成功后 24 h |
| MySQL | `media_file` | `id` / `identifier` / `filename` / `total_size` / `object_key` / `status` / `source_expires_at` | 长期；原片过期只改状态 |
| HTTP | JSON | `{status, uploadedChunks[], mediaId}` | 单次响应 |

### 2.2 一次 2 GiB 视频的实际开销

| 项 | 量 | 说明 |
| --- | --- | --- |
| 分片数 | 410 | `ceil(2050 MiB / 5 MiB)`，正好是上限 |
| 浏览器哈希 | 读 2 GiB 一遍 | Worker 内逐片 append，内存只驻留一片 |
| 上传请求 | 410 次 | 3 并发，理想情况 137 个 RTT 批次 |
| Redis 写 | 410 次 SADD | Lua 合并续期，一次 RTT |
| MinIO 写 | 410 个对象 + 1 次 compose | compose 是服务端内部拷贝，不走公网 |
| 服务端校验 | 读 2 GiB 一遍 | 合并后流式 MD5，**这是当前最大的额外 IO** |
| 落库 | 1 次 upsert | 唯一键冲突即更新 |

### 2.3 对象键的版本化（一个容易漏的细节）

```java
static String sourceKey(String identifier, String previousKey) {
    String base = "videos/" + identifier;
    return previousKey == null ? base : base + "-" + UUID.nameUUIDFromBytes(previousKey.getBytes());
}
```

场景：原片过期 → `ResultRetention`/`SourceRetention` 延迟删除旧对象 → 用户补传同一文件。如果新对象还叫 `videos/{md5}`，那条延迟的 DELETE 可能删掉刚上传的新对象。用「旧 key 的 UUIDv3 后缀」派生新 key，删除只会命中旧 key。

---

## 3. 技术选型与思考

| 决策点 | 选择 | 备选 | 为什么 | 代价 |
| --- | --- | --- | --- | --- |
| 分片大小 | 5 MiB | 1 / 10 / 64 MiB | S3/MinIO 非末片最小 5 MiB；再小则请求数、Redis 记录、对象数线性上涨；再大则单片重传成本高 | 2 GiB 要 410 个请求 |
| 分片上限 | 410 | 无上限 | 把单文件限制在 2,050 MiB，防止单任务吃满磁盘/内存 | 超过要改常量并回归 |
| 进度存储 | Redis Hash+Set | MySQL、浏览器 IndexedDB | 高频写、TTL 自动回收、Lua 原子续期 | Redis 丢进度要重传 |
| 合并方式 | MinIO compose | 服务端流式拼接 | 服务端内部拷贝，不经过应用内存/磁盘 | 仍需全量读校验 |
| 完整性 | 整文件 MD5 重算 | 信任 ETag、只校验分片 | ETag 不是整对象 MD5；分片校验不能防「片顺序/集合」错误 | 一次 2 GiB 读 |
| 并发控制 | 读写锁 + SET NX 门票 | 单分布式锁、DB 行锁 | 读锁让分片并发，写锁保证 merge/check 互斥；门票快速失败 | 多一个 Redis key |
| 前端哈希 | Web Worker + 单次遍历 | 主线程、两遍扫描 | 不卡 UI；一遍同时得到整文件与分片摘要 | 首次哈希仍是 O(size) |
| 去重键 | 整文件 MD5 | 文件名+大小、SHA-256 | 内容寻址，天然秒传；实现成本最低 | MD5 可构造碰撞，非安全边界 |

### 3.1 为什么是「先传后合并」而不是「预签名直传」

当前服务端转发每个分片，优点是：鉴权、大小/类型校验、片 MD5 校验都在服务端，MinIO 不暴露给浏览器。
代价是：2 GiB 要经过应用一次，占带宽和连接。

**如果重做**：改成预签名 PUT，浏览器直传 MinIO，服务端只发签名 + 收「完成回调」；分片清单和最终 MD5 仍由服务端校验。收益是应用层带宽归零，代价是要处理「签名泄露」「对象被覆盖」「回调丢失」三类问题。

### 3.2 为什么用 Redis 而不是 MySQL 记进度

- 分片确认是**高频、可丢、可重建**的：丢了最坏是重传，不会产生错误数据。
- TTL 天然清理僵尸会话，不需要定时任务。
- Lua 把「检查会话存在 + SADD + 双 key 续期」做成原子操作，避免 check-then-act 的竞态。

MySQL 只保留**最终事实**（`media_file`），所以 Redis 不是真相源，挂了大不了重传。

### 3.3 为什么合并后不「边合并边算」

`composeObject` 是服务端操作，应用拿不到合并过程中的字节流。要边合并边算，只能应用自己读分片、拼接、写对象——等于放弃 compose 的服务端拷贝优势，还要自己处理 2 GiB 的流式写出。当前选择「compose + 一次校验读」，实现简单且正确；如果 IO 成为瓶颈，可以改成「分片 Merkle 树 + 根哈希」，但客户端和服务端都要改协议。

---

## 4. 边界情况与失败处理

| 场景 | 触发条件 | 系统行为 | 面试怎么说 |
| --- | --- | --- | --- |
| 刷新页面后续传 | 会话还在 | `/check` 返回 `uploadedChunks`，客户端只传缺片 | 「进度在服务端，不在浏览器」 |
| 会话过期 | 超过 24 h 没动 | `/chunk` 返回 409；客户端重新 `/check` 建会话 | 「过期即重来，内容寻址保证不会重复存」 |
| 分片 MD5 错 | 网络损坏/客户端 bug | 422，客户端把 422 当可重试，最多 3 次 | 「服务端不信客户端摘要」 |
| 分片乱序/重复 | 3 并发、重试 | Set 去重；对象覆盖写 | 「分片天然无序，merge 时才有序」 |
| 缺片就 merge | 客户端 bug/恶意 | 409「尚有分片未上传」 | 「用 scard 而不是相信客户端」 |
| 合并时对象丢失 | MinIO 清理/人为删除 | `NoSuchKey` → 清 parts 集合 → 409，让客户端重传 | 「不猜哪片丢了，直接重置进度」 |
| 整文件 MD5 不匹配 | 客户端算错/内容被改 | 删合并对象 + 清 parts + 清分片 + 422「已重置进度」 | 「宁可重传，不落错库」 |
| 并发 merge | 双标签页/重试 | 第二个请求 423；已完成则直接返回 COMPLETED | 「门票快速失败，写锁做执行边界」 |
| merge 成功但响应丢失 | 网络断 | 客户端重试 → `findCompleted` 命中 → COMPLETED | 「merge 是幂等的」 |
| MySQL 写成功、清 Redis 失败 | Redis 抖动 | 只记 warn；MySQL 为准 | 「先写事实，再清缓存」 |
| 迟到的分片（merge 后） | 重试队列 | 会话空但 MySQL 已完成 → 静默成功 | 「迟到请求不报错，也不改状态」 |
| 原片过期后补传 | 超过 24 h | 新会话 → 合并 → `ON DUPLICATE KEY UPDATE` 恢复同一 `mediaId`，新 object key | 「内容不变，ID 不变，对象换新」 |
| 旧对象延迟删除 | 补传与清理并发 | 新 key 带旧 key 的 UUIDv3 后缀 | 「删除只命中旧 key」 |
| 存储被刷 | 上传接口无鉴权、无按用户配额 | 单文件 2 GiB 上限 + chunks 7 天 lifecycle；**没有用户配额** | 诚实说：单用户本地服务，多租户要加鉴权与配额 |

---

## 5. 面试可能问到的问题

### 5.1 基础追问

**Q1：为什么分片是 5 MiB？**
三个约束取交集：① S3/MinIO 的非末片最小 5 MiB，小于它无法用 compose；② 片越小，HTTP 往返、Redis 记账、MinIO 对象数越多，410 片已经是 2 GiB 的上限；③ 片越大，弱网重传的代价越高。5 MiB 在「请求数」和「重传成本」之间。

**Q2：为什么最大 410 片？**
`410 × 5 MiB = 2,050 MiB`，把单文件限制在 2 GiB 量级：单机解析一个 2 GiB 视频已经要占大量磁盘和 FFmpeg 时间，再大应该走对象存储直传 + 分机解析，而不是继续加片数。

**Q3：断点续传的「点」到底是什么？**
不是字节偏移，而是**已确认分片编号的集合**（Redis Set）。客户端拿到集合后只传差集。这样天然支持乱序、并发、重复。

**Q4：Redis 挂了怎么办？**
上传会话不可用，`/check` 会 503；用户重新上传即可。因为 `identifier` 是内容 MD5，重新上传会命中同一个 `mediaId`（如果原片还在），不会产生重复媒体。**不会丢已完成的视频**，只会丢「传了一半的进度」。

**Q5：为什么用读写锁，不用普通互斥锁？**
分片写之间不冲突，用读锁可以让 3 个并发分片真正并行；`check` 和 `merge` 会改会话/落库，必须写锁互斥。普通互斥锁会把分片串行化，2 GiB 上传会慢很多。

**Q6：SET NX 门票和写锁不是重复了吗？**
不重复。门票是**短租约的准入控制**：并发 merge 时让后来的请求立刻 423，不占线程排队；写锁是**执行边界**：即使门票 10 分钟后过期，写锁（看门狗续期）仍保证同一时刻只有一个 merge 在跑。

### 5.2 深挖

**Q7：MinIO 的 ETag 为什么不能当 MD5？**
普通 PUT 的 ETag 是对象 MD5；但 `composeObject`/multipart 的 ETag 是「各分片 MD5 的拼接再哈希 + `-partNum`」，不等于整对象 MD5。直接拿它和客户端 MD5 比会永远不相等。所以合并后流式重算。

**Q8：全量重算 2 GiB 不贵吗？**
贵，是一次完整的对象读。但它只发生在 merge 一次，相比「错内容被当成秒传、后续解析全错」的代价，这笔 IO 值得。优化方向：① 客户端上传时带分片 Merkle 根，服务端只校验树；② 合并时用 `SelectObject`/流式边读边算；③ 对小文件跳过（< 1 片直接算）。

**Q9：秒传有什么风险？**
三个：
- **MD5 碰撞**：攻击者可构造同 MD5 不同内容，导致「秒传」到错误内容。当前是单用户本地服务，不是安全边界；多租户应换 SHA-256 并加服务端抽样校验。
- **越权**：知道别人 MD5 就能拿到 `mediaId`。需要鉴权 + 归属校验。
- **隐私/存在性泄露**：MD5 可被用来探测「某文件是否被上传过」。可用 HMAC(secret, content) 作为 identifier，代价是失去跨用户秒传。

**Q10：两个标签页（或两个客户端）同时上传同一个文件会怎样？**
两者算出同一个 `identifier`，`/check` 走同一把写锁：先到者建会话，后到者拿到 `UPLOADING` + 同一份已传分片。分片都写同一个 key，`SADD` 幂等；merge 时门票只放一个进去，另一个 423 后重试拿到 COMPLETED。**不会产生两个 mediaId**。

**Q11：如果客户端在上传过程中改了文件内容？**
每片 MD5 由服务端重算，改内容会导致片 MD5 不匹配（422）；即使绕过，合并后的整文件 MD5 也对不上，会被删对象 + 重置进度。**identifier 与字节强绑定**。

**Q12：为什么客户端把 422 也当可重试？**
422 在这里表示「片 MD5 不匹配」，常见原因是传输损坏而不是内容错误。重传同一片最多 3 次，仍失败才报错——这是弱网恢复的一部分。

**Q13：上传完成后为什么不让系统自动解析？**
产品上把「上传」和「花钱解析」分开：用户可以先确认文件、再决定解析。技术上也让幂等边界更清晰——上传只产生 `mediaId`，解析才产生计费任务。

### 5.3 反例与缺陷（主动说，显得可信）

**Q14：这套上传方案最大的问题是什么？**
服务端转发所有字节 + 合并后全量校验，2 GiB 视频要过应用两遍 IO。生产应该：预签名直传 + 客户端分片 Merkle + 服务端只校验根哈希与抽样分片。当前实现是「正确优先、带宽其次」的取舍。

**Q15：没有用户配额，怎么防刷？**
只有单文件上限和 lifecycle 清理，确实没有按用户/按天的配额。生产要加：鉴权后的每日上传字节配额、未完成会话数量上限、按 IP/用户令牌桶、病毒扫描与内容类型嗅探。

**Q16：如果 MinIO 只返回 200 但对象是坏的？**
合并后的 MD5 校验会拦住；如果连校验都通过（概率极低），解析阶段 ffprobe 会失败并给出「无法读取视频容器」。两道防线。

### 5.4 系统设计延伸

**Q17：要支持 10 GiB 视频，改哪里？**
① 分片上限提到 2048（10 GiB / 5 MiB），或分片调到 16 MiB；② 改预签名直传，应用不转发；③ 校验改 Merkle 根；④ 解析改「边下边解析」或分片级并行，避免先落 10 GiB 本地盘；⑤ MinIO 生命周期与配额同步调整。

**Q18：如何做上传进度条？**
进度 = 已确认片数 / 总片数（不是字节，因为片等长，等价且简单）。服务端 `/check` 返回 `uploadedChunks`，客户端初始化时先把这部分算进 `completed`，所以刷新后进度不会归零。

**Q19：如何测试这条链路？**
仓库有 `scripts/verify-upload.py`（真实上传，保留对象与记录）；单测覆盖会话过期、缺片、MD5 不匹配、并发 merge；浏览器回归用 Chromium 实际跑哈希 Worker 和分片请求。面试时说「我不是只测了 happy path，异常路径有对应用例」。

**Q20：为什么原片只留 24 小时，结果留 30 天？**
原片是「可再生的输入」但占空间大；结果是「已付费的产出」，用户会反复看。过期后仍可看结果，想重新解析则提示补传同一文件（秒传恢复 `mediaId`）。这是存储成本与体验的折中。

---

## 6. 代码与证据索引

| 内容 | 位置 |
| --- | --- |
| 分片/合并/锁 | `server/src/main/java/com/videotrace/upload/UploadService.java` |
| MinIO compose 与校验 | `UploadObjects.java` |
| 内容唯一键与过期判定 | `MediaMapper.java` |
| 原片回收 | `SourceRetention.java`、`docs/interview/technical-notes.md` §原视频到期 |
| 前端哈希与并发 | `client/src/hash.js`、`hash.worker.js`、`upload.js` |
| 上传协议文档 | `docs/upload.md` |
| 真实上传验收 | `scripts/verify-upload.py` |
