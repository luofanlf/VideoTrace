# 02 限流、退避重试与 RocketMQ + Outbox 异步调度

> **电梯陈述（30 秒）**：解析是分钟级、按量计费的长任务，不能挂在 HTTP 请求里。提交时在同一个 MySQL 事务里写任务和 outbox，由后台扫描器投递到 RocketMQ，消费者拿 Redisson 锁执行。入口用 Redis 令牌桶限新任务，出口用共享令牌桶限所有模型调用；每个外部步骤最多 3 次，1 s/2 s 指数退避加抖动，并遵循服务端的 `Retry-After`。所有等待和尝试次数都落库，所以消息重投、进程重启都不会把退避和预算丢掉。

对应简历条目：

> 限流与异步调度：基于 Redis 令牌桶 + 指数退避重试限制恶意请求、兜底第三方接口抖动和 AI 调用成本；引入 RocketMQ + outbox 异步调度长耗时解析。

---

## 1. 链路（一次提交到一次消费）

```
POST /api/media/{id}/parse
  └─ TaskStore.submit（READ_COMMITTED 事务）
       ├─ SELECT media_file ... FOR UPDATE           ← 锁住内容行，串行化并发提交
       ├─ 查 (identifier, parse_version) 已有任务？   ← 有则直接返回，不扣令牌
       ├─ 原片是否可用？                              ← 过期 410
       ├─ 入口令牌桶 submissionWaitMillis()           ← 无令牌 429 + Retry-After
       ├─ INSERT parse_task
       ├─ INSERT parse_outbox(task_id)
       └─ COMMIT → 202 {taskId, status}
            │
            ▼
ParseQueue.pump()（单线程，每 500 ms）
  ├─ pendingDispatch(version)：status IN (QUEUED,RUNNING)
  │     AND (sent_at IS NULL OR sent_at < NOW()-15min)
  │     ORDER BY sent_at, task_id LIMIT 32
  ├─ producer.send(topic_version, key=taskId, body=ASCII(taskId))
  └─ dispatched(taskId)：sent_at = NOW()
            │
            ▼
RocketMQ（topic/group 带版本后缀）
            │
            ▼
ParseQueue.consume(taskId)
  ├─ store.work(taskId)；版本不符直接丢弃（旧版本的消费者不会跑新解析器）
  └─ ParseWorker.execute
       ├─ 已完成/失败？→ return
       ├─ tryLock("videotrace:parse:work:{identifier}:{version}")  ← 拿不到直接返回，不排队
       ├─ 再查一次终态
       ├─ awaitRetryWindow(retry_not_before)  ← 大于 5 s 抛 RetryLater，让 MQ 稍后重投
       ├─ begin() → generation+1, status=RUNNING
       ├─ 解析（ASR / 抽帧 / OCR / 章节）
       └─ 发布（带 generation 条件）或 fail()
```

---

## 2. 为什么是「Outbox + MQ」，而不是「直接发 MQ」

### 2.1 一段代码说清问题

```java
// 错误做法：先写库，再发消息
db.insert(task);          // 成功
mq.send(task);            // 失败 → 任务永远停在 QUEUED

// 错误做法：先发消息，再写库
mq.send(task);            // 成功
db.insert(task);          // 失败 → 消费者查不到任务
```

outbox 把「写任务」和「写待投递」放进**同一个本地事务**：

```java
INSERT INTO parse_task(...);
INSERT INTO parse_outbox(task_id);
// 同一事务提交：要么都有，要么都没有
```

发送失败只是 `sent_at` 为空，扫描器会补。**MySQL 事务是原子性的来源，MQ 只是传输。**

### 2.2 为什么不用 RocketMQ 事务消息

| 维度 | 事务消息 | Outbox |
| --- | --- | --- |
| 一致性 | 半消息 + 回查 | 本地事务天然原子 |
| 实现成本 | 要实现回查接口、处理回查超时 | 一张表 + 500 ms 轮询 |
| 可观测 | 要看 MQ 内部状态 | `SELECT * FROM parse_outbox` 就知道积压 |
| 延迟 | 低 | +0–500 ms |
| 重复 | 仍可能重复 | 仍可能重复 |

重复是两者共有的，所以消费端幂等无论如何都要做。既然幂等必须做，outbox 的简单性就更有价值。

### 2.3 扫描器的三个细节

```sql
SELECT o.task_id FROM parse_outbox o JOIN parse_task t ON o.task_id=t.id
WHERE t.parse_version=? AND t.status IN ('QUEUED','RUNNING')
  AND (o.sent_at IS NULL OR o.sent_at < NOW(6) - INTERVAL 15 MINUTE)
ORDER BY o.sent_at,o.task_id LIMIT 32
```

1. **只投未终结的任务**：`SUCCEEDED`/`FAILED` 不再投，避免无意义消息。
2. **15 分钟兜底**：`sent_at` 有值但消费者一直没完成（消息丢了、实例挂了），15 分钟后重投。**这是一个「至少一次」的补偿窗口，不是精确的重试间隔。**
3. **LIMIT 32**：一次最多投 32 条，避免 MQ 恢复瞬间打爆。

> 注意：如果 `send` 成功但 `dispatched()` 失败，`sent_at` 仍为空，下一轮（500 ms 后）会立刻重发——这是可接受的重复，消费端有锁和状态复查。

---

## 3. 限流：四个独立的令牌桶

`ParseLimits` 用一段 Lua 在 Redis 里实现令牌桶：

```lua
local capacity, rate = tonumber(ARGV[1]), tonumber(ARGV[2])
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local state = redis.call('HMGET', KEYS[1], 'tokens', 'updated')
local last = tonumber(state[2]) or now
local tokens = math.min(capacity, (tonumber(state[1]) or capacity)
                    + math.max(0, now - last) * rate / 1000)
local delay = 0
if tokens >= 1 then
    tokens = tokens - 1
else
    delay = math.ceil((1 - tokens) * 1000 / rate)
    redis.call('INCR', KEYS[2])          -- 被拒绝计数，便于观测
end
redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'updated', math.max(last, now))
redis.call('PEXPIRE', KEYS[1], math.ceil(capacity / rate * 1000) + 1000)
return delay
```

| 桶 | 容量 | 速率 | 保护对象 | 超限行为 |
| --- | ---: | ---: | --- | --- |
| `submit` | 20 | 10/s | 新解析任务入口 | 429 + `Retry-After`（秒，向上取整） |
| `asr`（实际是**出站总桶**） | 4 | 2/s | 所有 DeepSeek 调用（ASR/OCR/报告） | 线程 sleep 等待，最多等 10 s 再重试取令牌 |
| `qa` | 4 | 1/s | 问答与 Agent 的模型调用 | 3 s 内等到就继续，否则 429 |
| `embedding` | 8 | 2/s | 向量化（建索引 + 查询） | 在线 1 s、离线 10 s 超时 |

### 3.1 为什么用 Redis 时间而不是应用时间

`redis.call('TIME')` 让所有实例共享同一个时钟。如果各实例用自己的 `System.currentTimeMillis()`，时钟漂移会让「补充速率」算错，甚至出现负补充。用 Redis 时间，令牌桶在多实例下仍然一致。

### 3.2 为什么是令牌桶，不是滑动窗口/漏桶

- **滑动窗口**：精确控制「每 N 秒最多 M 次」，但实现要 ZSET，内存和复杂度都高；它不允许突发。
- **漏桶**：恒定速率流出，适合平滑流量，但会把正常突发也削掉。
- **令牌桶**：允许「攒着的容量」一次性用掉（突发），长期平均受速率约束。解析提交和模型调用都是「平时安静、偶尔连续几个」的形态，令牌桶更贴合。

代价：桶容量是硬编码的突发上限，容量 4 意味着最多 4 个并发出站调用——这是**故意的**，用来保护第三方配额和本机 CPU。

### 3.3 入口限流为什么放在事务里、且在去重之后

```java
Receipt existing = lookup(mediaId, version);
if (existing != null) return existing;      // 去重优先，不扣令牌
...
long wait = limits.submissionWaitMillis();  // 只有真的要建新任务才扣
```

如果先扣令牌再去重，用户重复点击会把自己的额度耗光。**「幂等请求不消耗配额」是一个容易被忽略但很重要的设计。**

---

## 4. 退避重试：三层预算

### 4.1 第一层：每个外部步骤最多 3 次

`parse_provider_call(task_id, step_name)` 是检查点表：

- `step_name` 例：`asr-w0-0`（第 0 窗第 0 段）、`ocr-0`（第 0 批）、`chapter-2-draft`、`chapter-2-critic`、`overview-0`。
- 每次真实调用前 `reserveCall`：`attempts+1`，超过 3 次返回 0 → 抛 `Rejected`，任务失败。
- 成功后 `completeCall` 把响应 JSON 写进去；重投时 `cachedCall` 直接复用，不再调用。

```java
int active = db.update("UPDATE parse_task SET attempts=attempts+1 WHERE id=? AND generation=? AND status='RUNNING'");
if (active == 0) return 0;                    // 任务被接管，旧执行失效
db.update("INSERT INTO parse_provider_call(task_id,step_name) VALUES(?,?) ON DUPLICATE KEY UPDATE attempts=attempts");
int charged = db.update("UPDATE parse_provider_call SET attempts=attempts+1
    WHERE ... AND attempts-attempt_base<3 AND response_json IS NULL");
```

`attempt_base` 是 `resume` 时把「已用次数」归零的锚点：**用户主动续跑，等于给失败步骤重新授予 3 次额度，但已成功的响应继续复用。**

### 4.2 第二层：1 s / 2 s 指数退避 + 抖动

```java
long delay = (1000L << (attempt - 1)) + ThreadLocalRandom.current().nextLong(251);
// attempt=1 → 1000–1250 ms；attempt=2 → 2000–2250 ms
```

- **为什么指数**：第一次抖动可能只是瞬时网络问题，快速重试；连续失败通常是对端过载，拉长间隔。
- **为什么加 0–250 ms 抖动**：双路并行时 ASR 和 OCR 可能同时收到 429，固定间隔会让它们同步重试，形成二次尖峰。
- **为什么最多 3 次**：成本上限。一次解析可能有几十个 step，单 step 无限重试会把一次任务拖成不可控的账单。

### 4.3 第三层：`Retry-After` 优先，且落库

```java
Duration retryAfter = parseRetryAfter(header, now);       // 支持秒数和 RFC 1123 日期
long wait = Math.max(backoff, retryAfter.toMillis());
if (retryAfter > 365 days) throw Rejected;                // 防脏数据把任务挂死
store.deferAttempt(taskId, generation, now.plus(wait));   // 只延长，不缩短
```

`retry_not_before` 存在 `parse_task` 上，意义是**跨进程、跨消息重投仍然有效**：

```java
// ParseWorker：如果距可重试时间还很久，直接让 MQ 稍后重投，别占着解码线程
TranscriptionClient.awaitRetryWindow(store.retryNotBefore(taskId));
// remaining > 5 s → throw RetryLater → 消费返回 RECONSUME_LATER
```

这是一个很值得讲的取舍：**等待也占资源**。ASR/OCR 线程池只有 4 个线程，如果一个 `Retry-After: 60` 的调用让线程睡 60 秒，两个视频就能把池占满。把「等待」转成「消息重投」，线程立刻释放。

两个分支还会互相保护：`deferAttempt` 只在更晚时更新（`retry_not_before IS NULL OR < ?`），所以 ASR 拿到 60 s、OCR 拿到 5 s 时，不会被 OCR 缩短成 5 s。

### 4.4 消费端为什么能安全重复

```java
if (finished(task)) return;                  // 拿锁前查一次
if (!lock.tryLock()) return;                 // 拿不到锁 → 直接 ACK，交给 outbox 15 min 后重投
try {
    task = store.work(taskId);
    if (finished(task)) return;              // 拿锁后再查一次（双检）
    long generation = store.begin(taskId);   // generation+1
    ...
} finally { lock.unlock(); }
```

四道保险：
1. `(identifier, version)` 唯一键：重复提交复用同一 task。
2. 锁：同一视频同一版本同一时刻只有一个执行者。
3. 终态双检：已完成/已失败不再跑。
4. `generation` 栅栏：即使两个执行者短暂并存，旧的那个所有写入都会失败。

---

## 5. 数据流转

| 环节 | 载体 | 数据 | 说明 |
| --- | --- | --- | --- |
| 提交 | HTTP | `{taskId, status}` + 202 | 同步只做「建任务」，不做解析 |
| 任务 | `parse_task` | `status/attempts/generation/retry_not_before` | 状态机 `QUEUED → RUNNING → SUCCEEDED/FAILED` |
| 待投递 | `parse_outbox` | `task_id/sent_at` | 一行一任务，主键去重 |
| 消息 | RocketMQ | body = ASCII 的 `taskId`，key = `taskId` | 消息体极小，状态全在 MySQL |
| 消费 | Redis | `videotrace:parse:work:{identifier}:{version}` | Redisson 锁，看门狗续期 |
| 调用检查点 | `parse_provider_call` | `step_name/attempts/attempt_base/response_json` | 成功响应即缓存 |
| 退避 | `parse_task.retry_not_before` | 绝对时间 | 跨重投有效 |

**为什么消息体只放 taskId**：消息越小越不容易丢/重复消费出问题；解析所需的一切（objectKey、version、pipeline）都能从 MySQL 查到，避免消息与 DB 不一致。

---

## 6. 技术选型与思考

| 决策点 | 选择 | 备选 | 为什么 | 代价 |
| --- | --- | --- | --- | --- |
| 异步载体 | RocketMQ + outbox | Kafka、RabbitMQ、DB 轮询 | 单机轻量、支持重投与消费组、outbox 补可靠性 | 多一个中间件；运维成本 |
| 投递可靠性 | 本地事务 + 扫描 | 事务消息、CDC/binlog | 实现简单、可查积压 | +0–500 ms 延迟 |
| 消费隔离 | topic/group 带版本 | 单 topic + 消息里带版本 | 版本切换时旧消息不会被新解析器消费 | topic 数量随版本增长 |
| 并发控制 | Redisson `tryLock` 不等待 | `lock()` 阻塞等待 | 重复消息不该占线程排队；拿不到就交给 outbox | 依赖 15 min 兜底 |
| 限流 | Redis Lua 令牌桶 | Guava RateLimiter（单机）、Sentinel | 多实例一致、可观测拒绝数 | 每次调用一次 Redis RTT |
| 退避 | 指数 + 抖动 + Retry-After | 固定间隔 | 兼顾快速恢复与对端过载 | 最坏 3 次仍有账单上限 |
| 等待策略 | 长等待转消息重投 | 线程 sleep | 释放稀缺解码线程 | 重投次数增加 |

### 6.1 为什么解析线程池只有 2 个 worker

`videotrace.parse.workers` 默认 2，同时决定：
- MQ 消费线程数（`ConsumeThreadMin/Max = 2`）
- `ParseBranches` 的线程池（`2 × 2 = 4` 个线程）
- 视频级信号量（2 个许可）

原因是瓶颈在 FFmpeg 和模型 QPS，不在 Java 线程。开更多 worker 只会让多个 FFmpeg 抢 CPU、让令牌桶排队更长。**限流的本质是保护下游，不是提高吞吐。**

### 6.2 解析版本为什么要参与 topic 命名

```java
static String versionedName(String prefix, String version) {
    return prefix + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(version.getBytes(UTF_8));
}
```

版本里包含：代码修订名 + 窗口秒数 + 每窗帧数 + 场景阈值 + 最小帧间隔（见 `DeepSeekSettings`）。改采样参数会派生出新的 `tl-v1-<uuid>`，于是：

- 旧的 `parse_provider_call` 检查点不会被新参数错误复用（step 名相同但语义不同）。
- 旧的 MQ 消息即使还在队列里，也会被旧版本的消费者组消费；新消费者组不会拿到它。
- 索引版本同样由向量空间 + BM25 参数派生，换模型不会污染旧索引。

**一句话：把「会影响结果的所有参数」编进版本号，版本号再进入唯一键、topic、group、index_version。**

---

## 7. 边界情况与失败处理

| 场景 | 系统行为 | 残留风险 / 怎么讲 |
| --- | --- | --- |
| MQ 启动时不可用 | outbox 一直 `sent_at IS NULL`，每 500 ms 重试；日志 15 s 节流 | 任务停在 QUEUED，恢复后自动补投 |
| 发送成功、标记失败 | 下一轮重发 | 重复消息，消费端幂等 |
| 消息重复 | 锁 + 终态复查 + generation | 无副作用 |
| 拿不到锁（别的实例在跑） | 直接返回并 ACK | 依赖 outbox 15 min 后重投；如果原实例正常完成，重投时终态直接跳过 |
| 消费进程崩溃 | 锁随看门狗停止而释放；消息未 ACK 会重投 | 已成功的 step 复用，不会重花 |
| 任务长时间 RUNNING（假死） | 15 min 后 outbox 重投；新执行 `begin` 升 generation | 旧执行醒来写入全部失败 |
| 429 提交 | HTTP 429 + `Retry-After` 秒数 | 前端提示「稍后重试」 |
| 第三方 429/503 | 最多 3 次，1 s/2 s + 抖动 + `Retry-After` | 仍失败则任务 FAILED，可 resume |
| `Retry-After` 很长 | 抛 `RetryLater`，消息重投；`retry_not_before` 落库 | 不占线程；重投时若还没到点继续抛 |
| 重试额度用尽 | `Rejected` → 任务 FAILED，错误信息截断 512 字符 | 用户可点「继续解析」重置失败步骤额度 |
| 供应商已收到、本地未记成功 | 重试会再发一次 | **at-least-once 的固有窗口**，不承诺 exactly-once |
| Redis 限流不可用 | `take()` 抛 `IllegalStateException` | 解析侧任务失败/重投；问答侧 500（限流不可用时不能放行） |
| outbox 积压 | 单轮 32 条、每 500 ms | 极端情况需要人工观察；生产应加积压指标 |

---

## 8. 面试可能问到的问题

### 8.1 基础

**Q1：为什么要异步？同步解析不行吗？**
一个 30 分钟视频要抽帧、ASR、OCR、写章节、审阅，几分钟到几十分钟。HTTP 连接撑不住，用户也不能关页面。异步后提交只做「建任务 + 入队」，202 返回 taskId，前端轮询状态。

**Q2：outbox 表会不会很大？**
每个任务一行，任务成功后保留，直到结果过期清理时随任务删除。按单用户规模可忽略；生产可以按「终态 + 7 天」归档。它同时是「投递审计」记录。

**Q3：消息体为什么只有 taskId？**
状态在 MySQL，消息只是「唤醒信号」。消息越小，重复/丢失的代价越小；消费者总能读到最新状态，不会消费到过期快照。

**Q4：为什么 topic 要带版本？**
解析器行为由版本决定（窗口、帧数、提示词）。如果共用 topic，滚动升级时旧消息会被新代码消费，产生「用新参数跑旧任务」的脏结果。版本化 topic/group 让新旧并行、互不干扰。

**Q5：`generation` 和 `attempts` 有什么区别？**
`generation` 是「第几次执行」，每次 `begin()` +1，用于写入栅栏；`attempts` 是「外部调用总次数」，用于可观测和 legacy 路径的 3 次上限。DeepSeek 路径的预算在 `parse_provider_call` 的 step 级。

### 8.2 深挖

**Q6：outbox 扫描器自己挂了怎么办？**
它和消费者在同一个进程里，进程挂了 MQ 消费也停了；重启后扫描器从 `sent_at IS NULL` 继续。多实例时每个实例都扫，重复发送由消费端幂等兜住。**没有单点，因为发送只是「重复也无害」的操作。**

**Q7：为什么 `tryLock` 不等待？拿不到锁任务不就没人跑了？**
消息被 ACK 后确实暂时没人跑，但 outbox 会在 15 分钟后重投。选择「不等待」是为了避免：一个 40 分钟的视频占着消费线程，后面 2 个消息排在队列里等锁，MQ 线程被堵死。**用延迟换吞吐**，代价是极端情况下最长 15 分钟延迟。

**Q8：15 分钟这个值怎么定的？**
它不是「一次解析最长多久」，而是「消息正常应该多久内被确认」。定太小会频繁重复投递，定太大则故障恢复慢；15 分钟对分钟级解析是折中。更严谨的做法是加心跳（`heartbeat_at`），按「最后心跳超过 N 分钟」判定假死，而不是按发送时间。

**Q9：令牌桶的 Lua 是原子的吗？为什么不会被并发打穿？**
Redis 单线程执行 Lua，整个脚本原子。`HMGET` + 计算 + `HSET` 之间没有其他命令插入，所以两个并发请求不会同时读到「还有 1 个令牌」。

**Q10：令牌桶的 key 为什么带 `{}`？**
`videotrace:parse:limits:{asr}` 和 `...:denied` 用 hash tag 保证落在同一个 Redis Cluster slot，Lua 里操作两个 key 才不会报 CROSSSLOT。

**Q11：为什么入口桶容量 20、速率 10/s，而出站只有 4/2？**
入口只是「建任务」，很便宜；出站是真实模型调用，贵且慢。入口放宽让用户可连续提交几个视频排队，出站收紧保护供应商配额和本机 CPU。

**Q12：重试为什么不用 Spring Retry / Resilience4j？**
Spring AI 自带 `RetryTemplate`，但它不知道「这个步骤之前是否已经成功」「这次重试是否跨消息重投」。我们的预算和检查点在 MySQL 里，必须由 `DeepSeekCalls` 统一扣减，所以显式把 Spring AI 的重试设为 1 次，避免两套重试叠加。

**Q13：如果第三方一直 500，任务会怎样？**
每个 step 3 次后抛 `Rejected`，任务 `FAILED` 并记录原因。用户可 `POST /resume`，失败步骤重新获得 3 次额度，已成功步骤复用响应。**不会无限重试，也不会让用户从头再花钱。**

**Q14：resume 会不会重复计费？**
已成功的 step 有 `response_json`，`cachedCall` 直接返回；只有失败/未完成的 step 会重新调用。唯一例外是「供应商已处理、本地未落检查点」的窗口，这与正常重试的窗口相同。

### 8.3 反例与缺陷

**Q15：这套调度最大的坑是什么？**
没有心跳，靠 15 分钟超时判定假死；如果解析本身超过 15 分钟且消费者还活着，outbox 会重复投递（虽然锁会挡住），产生无意义的消息。更严谨的做法是加 `heartbeat_at`，由 worker 定期续期，扫描器只重投心跳过期的任务。

**Q16：outbox 轮询对 MySQL 有压力吗？**
每 500 ms 一次带索引的查询（`idx_dispatch`），单机可忽略。任务量大时应该改成「延迟队列 + 事件驱动」，或者用 CDC 订阅 binlog。

**Q17：为什么不做优先级队列？**
当前所有解析同优先级，先提交先解析。生产可以按视频时长/用户等级分 topic；RocketMQ 支持消息优先级有限，通常用多 topic 模拟。

**Q18：限流被绕过怎么办？**
入口限流只按「全局桶」，没有按用户/IP 维度。单用户本地服务够用；多租户要改成 `{user}:{bucket}` 维度，并在网关层做第一道。**这是当前实现的真实边界，不要吹成「防刷」。**

### 8.4 系统设计延伸

**Q19：如何支持每天 1 万个视频？**
① 解析 worker 独立部署、按 CPU 扩容；② 每视频一个 MQ 队列/分片，避免长视频堵住短任务；③ 出站令牌桶改成按供应商配额分配；④ outbox 扫描改成分片扫描（按 task_id 取模）；⑤ 存储分层，原片进低频/归档。

**Q20：如何观测积压？**
`SELECT COUNT(*) FROM parse_outbox WHERE sent_at IS NULL`（待投递）、`parse_task WHERE status='QUEUED'`（排队）、`RUNNING` 且 `started_at` 超过阈值（假死）、`parse_provider_call` 的 attempt 分布（谁在重试）。这四个指标足够定位「卡在哪一层」。

---

## 9. 代码与证据索引

| 内容 | 位置 |
| --- | --- |
| 提交事务 / 去重 / outbox | `server/src/main/java/com/videotrace/parse/TaskStore.java` |
| 投递与消费 | `ParseQueue.java` |
| 消费执行与锁 | `ParseWorker.java` |
| 限流 Lua | `ParseLimits.java` |
| 重试与检查点 | `DeepSeekCalls.java`、`TranscriptionClient.java` |
| 429 响应头 | `ParseErrors.java` |
| 版本派生 | `DeepSeekSettings.java` |
| 退避验收 | `docs/interview/technical-notes.md` §CompletableFuture、`README.md` §解析服务配置 |
