# VideoTrace 架构总览

> 一句话：把「长视频」拆成**可检索、可引用、可回查**的时间轴证据，再用**有界**的检索与 Agent 在上面回答多跳问题。
>
> 面试时的定位：这不是一个「调大模型 API」的 Demo，而是一个把**不可靠的长耗时外部调用**（FFmpeg、ASR、Chat）装进**可恢复、可去重、可计费、可评测**的工程骨架里的视频 Agent 平台。

---

## 0. 项目定位与功能地图

**要解决的问题**：课程、访谈、会议这类长视频信息密度低。纯字幕 RAG 只能检索文字，回答「老师在第 17 分钟指着图说了什么」时无能为力；纯视频大模型能给概述，但给不出「第几秒、哪句话、哪一帧」的可核对位置。

**产品目标**：把视频拆成**带原片时间的证据**，让问答的每个结论都能回到具体的时间区间与原帧。

| 用户路径 | 用户做什么 | 系统给什么 |
| --- | --- | --- |
| 上传 | 选文件，可暂停/刷新/换网络后继续 | 断点续传、秒传、稳定的 `mediaId` |
| 解析 | 点「开始解析」，可关页面 | 时间轴、大纲、可回看的原帧 |
| 提问 | 问事实、时间、总结、跨章、画面 | 带 `[#n]` 引用的答案、时间跳转、可选的「调查过程」 |

**功能地图**

| 能力 | 实现 | 面试时的一句话 |
| --- | --- | --- |
| 大文件上传 | 5 MiB 分片 + Redis 进度 + MinIO compose + 整文件 MD5 | 内容寻址，传一半能续，传完能秒传 |
| 异步解析 | outbox + RocketMQ + Redisson 锁 + generation | 至少一次投递，效果上只解析一次 |
| 双模态证据 | ASR + 关键帧，统一原片时间 | 语音是区间，画面是瞬间，都编号可引用；画面按需读取原帧 |
| 大纲 | 时间轴按批次摘要合并 3–15 章 | 模型决定摘要和章节边界，引用时间由数据库证据决定 |
| 混合检索 | BGE-M3 dense + Lucene BM25 + RRF | 语义和字面各管一半，谁挂都能降级 |
| 问答 | 路由 + 三层记忆 + JSON 契约 + 引用校验 | 没有出处的句子过不了校验 |
| Agent | 四个只读工具 + 硬预算 + 回退 | 模型决定查什么，系统决定能花多少 |
| 生命周期 | 原片 24 h、结果 30 天、派生索引可重建 | 过期不影响已发布结果的读取 |

**四个真正的难点**（也是面试的主线）

1. **长耗时 + 不可靠的外部调用**：FFmpeg、ASR、Chat 都可能超时/限流/返回脏数据，要能重试、能续跑、不重复计费。
2. **成本**：一次解析几十次模型调用；重复提交、重复消息、Agent 多轮都会放大账单，必须有幂等和预算。
3. **证据对齐**：30 秒的语音、瞬间的画面、10 秒的时间轴行、120 秒的章节，四套时间粒度要能互相映射且不造假精度。
4. **可评测**：没有固定题单和 holdout，「检索变好了」只是感觉；有评测才敢说 0.914 和 +13.3pp。

---

## 1. 系统边界

| 维度 | 现状 | 面试时要说清楚 |
| --- | --- | --- |
| 部署 | 单机 Docker Compose + 一个 Spring Boot 进程 + 一个 React 前端 | 不是多租户 SaaS；限流、鉴权、配额按单用户设计 |
| 输入 | 本地视频 ≤ 2,050 MiB（410 × 5 MiB），mp4/mkv/webm 等常见容器 | 超限直接 400；格式由 ffprobe 判定 |
| 输出 | 时间轴行（`seq`+时间+来源）、大纲、带 `[#n]` 引用的问答、可跳转原帧 | 引用不是装饰，服务端会校验 |
| 外部依赖 | DeepSeek（ASR / Chat）、BGE-M3（Ollama）、Qdrant、RocketMQ、MySQL、Redis、MinIO | 每个依赖都有降级或恢复路径，见 §8 |
| 规模假设 | 单实例 2 个视频并发解析；单视频几十到几百章 | 可水平扩展到多实例，见 §9 追问 |

---

## 2. 一页纸架构图

```mermaid
flowchart TB
  subgraph client["浏览器 · React 19 + Vite"]
    C1["上传组件<br/>5 MiB 分片 · 3 并发 · MD5 Web Worker"]
    C2["解析 / 时间轴页<br/>大纲 · 证据行 · 原帧"]
    C3["问答面板<br/>引用跳转 · 调查过程"]
  end

  subgraph access["接入层 · Spring Boot 3 / JDK 21"]
    A1["UploadController<br/>/check /chunk /merge"]
    A2["ParseController<br/>submit · status · timeline · ask · frames"]
  end

  subgraph write["写链路：上传 → 解析 → 发布"]
    W1["UploadService<br/>Redis 会话 · MinIO compose · 整文件 MD5"]
    W2["TaskStore.submit<br/>media 行锁 · 内容+版本去重 · outbox"]
    W3["ParseQueue<br/>Outbox 500ms 扫描 · 版本化 topic"]
    W4["ParseWorker<br/>Redisson 锁 · generation 栅栏"]
    W5["ParseBranches<br/>CompletableFuture 双路"]
    W6["ASR 支路<br/>30 s WAV 分段 · step 检查点"]
    W7["视觉支路<br/>抽帧 12/窗"]
    W8["大纲<br/>批次摘要 → 3–15 章"]
    W9["发布事务<br/>timeline + chapters + evidence + index job"]
    W10["IndexService<br/>Qdrant dense · Lucene BM25"]
  end

  subgraph read["读链路：路由 → 检索 → 作答"]
    R1["ConversationService<br/>会话锁 · 意图分流 · 追问改写"]
    R2["RetrievalService<br/>显式时间 / 选章 / 全片"]
    R3["混合检索<br/>Dense + BM25 → RRF → 邻行"]
    R4["ContextBuilder<br/>三层记忆 + 8k 字符预算"]
    R5["QaService one-shot<br/>JSON 契约 + 引用双向校验"]
    R6["AgentOrchestrator<br/>search · read_range · read_chapter · read_frames"]
    R7["回答 + 引用 + trace<br/>qa_agent_run"]
  end

  subgraph store["共享状态"]
    M[("MySQL 8<br/>事实 / 发布结果 / 会话")]
    RD[("Redis<br/>分片进度 · 令牌桶 · 锁 · 向量缓存")]
    O[("MinIO<br/>chunks / videos / parse-frames")]
    Q[("Qdrant<br/>章节与时间轴向量")]
    L[("Lucene<br/>堆内 BM25")]
  end

  subgraph ext["外部服务"]
    D["DeepSeek<br/>ASR · Chat"]
    E["BGE-M3 / Ollama<br/>1024 维向量"]
  end

  C1 --> A1 --> W1 --> W2 --> W3 --> W4 --> W5
  W5 --> W6
  W5 --> W7
  W6 --> W8
  W7 --> W8
  W8 --> W9 --> W10
  C2 --> A2
  C3 --> A2 --> R1 --> R2 --> R3 --> R4
  R4 --> R5
  R4 --> R6
  R5 --> R7
  R6 --> R7

  W1 --> RD
  W1 --> O
  W2 --> M
  W3 --> M
  W4 --> M
  W6 --> D
  W7 --> D
  W7 --> O
  W8 --> D
  W9 --> M
  W10 --> Q
  W10 --> L
  W10 --> E
  W10 --> M

  R2 --> M
  R3 --> Q
  R3 --> L
  R4 --> M
  R5 --> D
  R6 --> D
  R7 --> M
```

> 同一张图的可视版：[architecture.png](assets/architecture.png)（白板/投屏）、[architecture.svg](assets/architecture.svg)（可缩放，放进 PPT 或简历附件）。生成脚本：[render_architecture.py](assets/render_architecture.py)，改文案后重跑即可同步 PNG 与 SVG。

---

## 3. 分层职责

| 层 | 关键组件 | 只做一件事 | 不做什么 |
| --- | --- | --- | --- |
| 交互层 | `client/src/upload.js`、`hash.js`、`prepare.js`、`ParseTimeline.jsx`、`AskPanel.jsx`、`AgentTrace.jsx` | 分片、续传、渲染、引用跳转 | 不判业务对错，不拼提示词 |
| 接入层 | `UploadController`、`ParseController` | 参数校验、HTTP 语义（202/409/422/423/429/503） | 不做编排 |
| 写入编排 | `UploadService`、`TaskStore`、`ParseQueue`、`ParseWorker` | 幂等、排队、锁、代次栅栏 | 不解析媒体 |
| 解析流水线 | `VideoParser`、`ParseBranches`、`MediaExtractor`、`DeepSeekAsr`、`OutlineGenerator` | 产出带原视频时间的证据与大纲 | 不决定问答怎么用 |
| 检索 | `RetrievalService`、`IndexService`、`QdrantIndex`、`LuceneBm25Index`、`Bm25IndexCache` | 召回、排序、路由、降级 | 不生成答案 |
| 生成 | `QaService`（one-shot）、`AgentOrchestrator`（ReAct） | 在证据约束下作答 | 不能引用未返回的行 |
| 记忆 | `ConversationStore`、`ConversationService`、`ConversationSummary`、`ContextBuilder` | 会话隔离、三层记忆、预算 | 不把摘要当可引用事实 |
| 事实存储 | MySQL 11 张表 | 唯一事实来源 | 不存大对象 |
| 派生存储 | Qdrant、Lucene、Redis 缓存 | 可重建、可删除 | 不能成为唯一真相 |

**一条最重要的架构原则：MySQL 是唯一事实来源，Qdrant / Lucene / Redis 都是可重建的派生数据。** 所以索引失败不影响已有问答（BM25/时间直查仍在），索引可以按 `index_version` 重建，过期清理只删派生数据。

---

## 4. 三条主链路

### 4.1 写入一：上传与秒传

```mermaid
sequenceDiagram
  autonumber
  participant B as 浏览器
  participant U as UploadController
  participant R as Redis
  participant O as MinIO
  participant DB as MySQL

  B->>B: 单次遍历：整文件 MD5 + 每片 MD5（Web Worker，只驻留一片）
  B->>U: POST /api/upload/check {md5, filename, size, chunks}
  U->>DB: findCompleted(md5)（含原片是否可用）
  alt 已完成且原片可用
    DB-->>U: mediaId
    U-->>B: COMPLETED（秒传，0 字节上传）
  else 新会话或续传
    U->>R: Lua：建会话 / 续期 24h，返回已传分片
    U-->>B: NEW / UPLOADING + uploadedChunks
    loop 最多 3 并发，每片最多 3 次重试
      B->>U: POST /api/upload/chunk（片 MD5）
      U->>U: 重算片 MD5 + 校验片长
      U->>O: chunks/{md5}/{index}
      U->>R: SADD parts（Lua 同时续期）
    end
    B->>U: POST /api/upload/merge
    U->>R: SET NX 合并门票（10 min）
    U->>R: 读会话 + 校验 scard(parts)==count
    U->>O: composeObject → videos/{md5}
    U->>O: 流式重算整文件 MD5
    U->>DB: upsert media_file（唯一键 identifier）
    U->>O: 清理 chunks/
    U->>R: 删除会话
    U-->>B: COMPLETED + mediaId
  end
```

1./check 首先

1.1判断mysql中是否有完整视频md5，如果有说明有已有完整视频，直接返回秒传

1.2没有完整视频，建立redis会话（videotrace:upload:{md5}          Hash  → name / size / count   （会话档案）），新建

​                            如果已有会话，续期24h，返回已有分片

redis lua

```redis
1  local size = redis.call('HGET', KEYS[1], 'size')      -- 读：这个 MD5 建过会话吗
2  if size and size ~= ARGV[2] then return -1 end         -- 判：大小对不上 → 冲突
3  if not size then                                       -- 分支：第一次见
4      redis.call('DEL', KEYS[2])                         --   清可能残留的旧账本
5      redis.call('HSET', KEYS[1], 'name', ARGV[1], 'size', ARGV[2], 'count', ARGV[3])
6  end
7  redis.call('EXPIRE', KEYS[1], ARGV[4])                 -- 续期档案
8  redis.call('EXPIRE', KEYS[2], ARGV[4])                 -- 续期账本
9  if size then return 1 else return 0 end                -- 回：老会话 / 新会话
```



2./chunk

2.1浏览器webworker 3片并发上传，每片最多3次重试

2.2服务端**不信任客户端**：收到后重算这一片的 MD5，再核对片长（尾片按实际剩余字节），对不上就 422 让它重传。

2.3顺序是**先写 MinIO `chunks/{md5}/{index}`，再用 Lua `SADD` 登记编号**（同时续期）。不能反：先记账后写盘，账上就会出现“实际不存在的片”。



3。/merge

3.1 校验片数，MinIO compose计算md5

3.2 写入mysql，清理chunks，删除会话





问题：

1.为什么需要会话（hash）和parts（set），redis键都是怎么样的？

| 键                              | 类型                    | 内容                                | TTL                  |
| ------------------------------- | ----------------------- | ----------------------------------- | -------------------- |
| `videotrace:upload:{md5}`       | **Hash**                | `name` / `size` / `count`           | 86400s，滑动         |
| `videotrace:upload:{md5}:parts` | **Set**                 | 已收片号，如 `{0,2,5}`              | 86400s，和上面同步续 |
| `videotrace:upload:{md5}:lock`  | **Hash**（Redisson 用） | `mode` + `uuid:threadId → 重入计数` | 30s，watchdog 续     |

hash存的是视频信息和期望值，合并对账时只需要scard(parts) == session.count判断有没有收齐分片

（为什么不用bitmap而用set？）理论上 Bitmap 更省：410 位 = 52 字节但是前端要拼出跳过列表得遍历，Set 的成员就是片号，**可读性和调试性**

2.为什么先写minio再登记编号  minio的写入也是幂等的，如果在set里登记了编号但是minio没有写入的话那么这片永远补不上，反过来的话只不过多传一次这个分片





### 4.2 写入二：提交 → 异步解析 → 原子发布

```mermaid
sequenceDiagram
  autonumber
  participant B as 浏览器
  participant P as ParseController
  participant DB as MySQL
  participant Q as ParseQueue
  participant MQ as RocketMQ
  participant W as ParseWorker
  participant F as FFmpeg
  participant D as DeepSeek
  participant O as MinIO

  B->>P: POST /api/media/{id}/parse
  P->>DB: BEGIN → SELECT media_file FOR UPDATE
  P->>DB: 查 (identifier, parse_version)
  alt 已有任务
    DB-->>P: taskId（不再扣令牌）
  else 新任务
    P->>P: 入口令牌桶（容量 20 / 10 QPS）
    P->>DB: INSERT parse_task + parse_outbox → COMMIT
  end
  P-->>B: 202 {taskId, status}
  Q->>DB: 扫 outbox（500 ms；未发送或 15 min 未确认）
  Q->>MQ: send(taskId)（topic/group = 版本名 Base64 后缀）
  MQ->>W: consume(taskId)
  W->>W: Redisson tryLock(identifier, version)，拿不到直接返回（等重投）
  W->>DB: 复查非终态；begin → generation+1
  W->>O: 下载源视频到临时目录
  W->>F: ffprobe 时长 / 轨道
  par 语音支路
    W->>F: 按窗提 16 kHz WAV
    W->>D: ASR（≤30 s/段；step=asr-wN-i）
  and 视觉支路
    W->>F: 抽帧（首帧 + 切镜；12/窗）
    W->>O: 上传 JPEG
  end
  W->>W: thenCombine 汇合 → TimelineAssembler
  W->>D: 批次摘要 → 合并 3–15 章大纲
  W->>DB: 单事务发布（WHERE generation=? AND status='RUNNING'）
  P-->>B: GET /api/parse-tasks/{id} → SUCCEEDED
```

### 令牌桶限流

**1.why令牌桶？**

因为只有令牌桶算法能同时满足 **限制平均速率 和 允许突发流量** 这两个核心需求，用户体验最好。

1. **对比固定窗口（Fixed Window）：解决‘临界突发’风险** 固定窗口太死板。如果我限制每秒 60 次，可能会出现‘第 0.9 秒来了 60 次，第 1.1 秒又来了 60 次’的情况。虽然每秒都没超标，但在 0.2 秒内瞬间涌入 120 次请求，容易把服务打挂。令牌桶是基于流速的，平滑地解决了这个问题。
2. **对比漏桶（Leaky Bucket）：解决‘响应迟钝’问题** 漏桶强制请求像滴水一样匀速通过。如果现在服务器很空闲，突然来了一波正常请求，漏桶也会强行让它们排队，导致用户响应变慢。 而令牌桶允许‘攒令牌’。如果有库存，突发流量可以瞬间拿走令牌立即执行，不需要无意义的排队，这对互联网业务的用户体验至关重要。
3. 对比滑动窗口：任意连续 60 秒最多放行 100 次。如果这 100 次集中在一瞬间用完，后续请求可能要等近 60 秒，额度才会释放。



**2.how令牌桶**

用一个 Redis Hash 存「剩余令牌 + 上次补充时间」，每次请求进来时用一段 Lua **惰性补桶 + 原子扣减**；不跑定时任务往桶里放令牌。

**1. Redis 数据结构设计** 我没有用 String，而是用了一个 **Hash 结构**来存储**令牌桶的状态**。 Key 设计为 `rate_limiter:{api_path}`请求id，Hash 里面存两个字段：

- `last_time`：上次更新令牌的时间戳（毫秒）。
- `tokens`：桶里当前剩下的令牌数量。

**2. Lua 脚本的执行逻辑（核心）** 当一个请求进来时，我会执行一段 Lua 脚本，传入 **三个参数**：

- `rate`（生成速率，10个/秒）
- `capacity`（桶容量，攒60个）
- `now`（当前更新令牌时间戳）

**3. 执行流程（Lua 脚本内部逻辑）** 当一个请求进来时，我执行 Lua 脚本，逻辑分为三步：

- **第一步：计算该补多少票（惰性计算）** 脚本先取出上次更新令牌的时间戳，计算当前时间与上次时间的差值。 根据公式 `(当前时间 - 上次时间) * 生成速率`，算出这段时间应该新生成多少个令牌，加到桶里（但不能超过桶容量）。
- **第二步：判断够不够** 检查此时桶里的 `tokens` 是否大于 1。
- **第三步：原子扣减**
  - **如果够**：扣掉 1 个令牌，更新 `last_time` 为当前时间，返回成功。
  - **如果不够**：不扣减，直接返回失败（限流）。

**总结**： 这一整套逻辑在 Redis 里是作为**一条命令**执行的，把补令牌，判断是否够令牌和扣减令牌放在一个lua脚本中执行，防止两个请求同时读到令牌桶中剩余一个令牌，都放行。

设置redis key ttl一分钟，过期后下一次请求进来创建新桶



### **指数退避重试**

调用第三方大模型 API 时常遇到网络波动或接口限流。直接失败对用户的体验很不好，我们宁愿多等几秒尝试增加任务成功的几率，就此引出了**指数退避重试机制解决**这个痛点。

#### **Q1: 为什么采取指数退避而不是其他的时间梯度？**

1. 立即重试。

报错的瞬间立刻再发请求。如果网络正在抖动，立刻发大概率还是报错，纯属白费力气。

1. 固定间隔重试。

强制约定每隔两秒重试一次。一旦第三方API大面积宕机，系统里所有失败的任务都会每隔两秒准时发起一波集体冲锋。这极易引发羊群效应，直接把对方服务器彻底打死，或者触发对方的风控安全机制，导致咱们的IP被拉黑。

1. 指数退避。

选择指数退避（比如等待1秒，2秒，4秒，8秒），本质上就是给对方服务器留出喘息恢复的时间。对方故障越久，咱们系统退避等待的时间就越长。这既不空耗咱们自己的线程算力，也避免了把下游第三方服务逼上绝路。

### 实现流程

我没有重复造轮子，是直接基于 **RocketMQ 消费者原生的重试策略** 来实现的，因为它天然就支持阶梯式的时间等待。

**具体流程如下：**

1. **异常捕获** 如果调用大模型 API 出现网络抖动或超时，我会在业务代码的 catch 块中捕获异常，并直接向 MQ 返回稍后重试状态码。
2. **指数退避** 一旦我返回了‘稍后重试’，RocketMQ Broker 会自动把这条消息挂起。 它会按照默认的 **延迟级别**来进行重试：第一次失败等 10s，第二次 30s，第三次 1m... 时间逐级拉长，有效防止下游服务雪崩。
3. **最终一致性** 我不能让它无限重试。我在**配置文件**里设置了 **Max Reconsume Times = 3**（最大重试 3 次）。 如果第 3 次还是失败，RocketMQ 会自动把这条消息扔进 **DLQ（死信队列）**。一旦有消息进来，立刻通知人工介入，从而保障数据的**最终一致性**。

### 兜底策略

#### **Q1: 你怎么去解决幂等性？**

**你重试了 3 次，万一第一次其实调用成功了，只是因为网络超时没收到响应。你重试第二次，会不会导致重复扣款或者重复下单？**

我在本地数据库层面做了兜底防守。

具体做法是，我在业务表中针对任务流水号建立了**唯一索引**。假设极端情况下网络其实通了，但由于超时触发了 MQ 的第二次重试，导致系统重复写入，数据库会直接抛出唯一键冲突异常。 我在代码里专门捕获这个冲突异常，将其当做正常处理完毕，向 MQ 返回消费成功。这样就利用数据库层面的物理限制，确保了本地绝对不会产生重复的脏数据。

#### **Q2: 你重试了 3 次还是失败怎么办**

我不能让它无限重试。我在配置文件里设置了 **Max Reconsume Times = 3**（最大重试 3 次）。 如果第 3 次还是失败，RocketMQ 会自动把这条消息扔进 **DLQ（死信队列）**。一旦有消息进来，立刻通知人工介入，从而保障数据的**最终一致性**。



### **整个解析流程**

**1.** 点解析：服务端查这个视频这个版本解析过没。

**2.** 没解析过：写一条任务到数据库，再写一条“待发送”。

- `parse_task` 是**正式工单**：这活儿是什么、干到哪了；
- `parse_outbox` 是**待发货清单**：这一单还没交给队列。

```
parse_task                            parse_outbox
──────────────                        ──────────────
id          任务号                     task_id   任务号
identifier  哪个视频                   sent_at   什么时候送出去的
parse_version 用哪版解析                           NULL = 还没送
status      QUEUED / RUNNING                   （靠这个字段扫表）
            / SUCCEEDED / FAILED
```

**3.** 立刻返回 taskId，用户可以关页面。

**4.** 后台每半秒扫“待发送”，把 taskId 丢进消息队列。

应用启动时起一个每 500ms 跑一次的后台线程，扫 `parse_outbox` 里“没发出去或超时没确认”的任务号，发给 RocketMQ，发成功了才打标记；发失败什么都不做，下一轮继续——任务永远在库里，丢不了。

**扫表的 SQL：**

```sql
SELECT o.task_id FROM parse_outbox o JOIN parse_task t ...
WHERE t.parse_version = ?                    -- 只发本版本
  AND t.status IN ('QUEUED','RUNNING')        -- 已完成/已失败的不发
  AND (o.sent_at IS NULL                      -- 没发过
       OR o.sent_at < NOW(6) - INTERVAL 15 MINUTE)  -- 或发了 15 分钟还没被确认
ORDER BY o.sent_at, o.task_id
LIMIT 32
```

三个细节：

- **按版本过滤**：老版本的任务不会被新版本的服务发出去；
- **15 分钟补发**：发出去但消费端一直没确认的，当成丢了重发一次；
- **`LIMIT 32`**：一轮最多 32 条，避免单轮占太久、也不至于一次打爆队列。

**5.** 消费者拿到 taskId：先看有没有别人在跑、是不是已经跑完，都没有才开干。

**6.** 开干时每调一次大模型，先看限流放不放行、上次失败要等到几点。



### **消息队列背景**

视频解析是典型的长耗时业务：抽音轨、抽帧、调大模型，一条链路几分钟。同步做的话，HTTP 会超时，Tomcat 线程也会被占死，十几个人就能把服务打瘫。

**延迟重试的阶梯、死信、积压可见性**，MQ 都是现成的；自己写要造三样东西。

**引入RocketMQ后，遇到网络抖动只需向Broker返回重试状态即可。消息交由底层的阶梯延迟机制去处理，当前工作线程被立刻释放，做到了极其纯粹的资源隔离。**

RocketMQ在这里充当了标准的物理缓冲层。面对未来可能的高并发压力，系统不需要重构任何核心代码，就可以直接将消费者逻辑剥离出去，独立部署为专用的高算力计算集群。



**q1:为什么选择rocketmq**

RocketMQ 提供了极度丰富的业务级特性。例如 项目中实现应对网络抖动的指数退避重试，直接复用了 RocketMQ 原生的**阶梯延迟消息与死信队列机制**。未来系统若需拓展会员支付或高并发订单模块，其自带的**分布式事务消息也能直接支撑**，大幅降低了后续架构演进的成本。对于消息的积压能力要强于rabitmq，对于视频解析这种消费远慢于生产的业务环境容易造成大量消息积压服务雪崩



**q2:怎么处理重复消费**

**一句话原则**：MQ 只保证「至少一次」（at-least-once），重复投递是必然的，所以把幂等做在消费端

第一层是唯一键 `(identifier, parse_version)`（这个version随模型，抽帧参数改变而变化），保证同一个视频同一个解析版本不会建出两条任务，挡住用户重复点击和消息重投导致的重复入队。第二层是消费时先校验版本、再查状态，已经完成的任务直接返回。第三层是 Redis 锁，维度是 `identifier + 版本`，用 `tryLock` 而不是 `lock`，抢不到就丢弃，



**Q3.怎么处理消息堆积**

1. **要解决积压的问题，可以通过扩容消费端的实例数来提升总体的消费能力。**

> 必须同时**增加 Topic 的 MessageQueue（队列）数量**。

> 因为在 RocketMQ 中，消费者是基于队列分配的（默认平均分配算法），一个队列同一时间只能被一个消费者消费。如果队列只有 4 个，我加再多机器也没用。所以我必须把队列数也扩容到 10 个以上，确保每个消费者都有活干。

**生产者端优化**

1. **控制生产速度**：例如在生产者端设置限流机制，避免消息生产速度过快



**Q4.怎么处理消息丢失**

我的思路是“不把可靠性押在 MQ 上”。生产端用事务性发件箱：任务和待发记录在同一个事务里落库，后台扫描投递，只有发送成功才写 `sent_at`，失败或崩溃都会在下一轮重发；超过 15 分钟还没被消费确认的，再补发一次。Broker 配了同步刷盘，进程崩溃不丢。消费端处理完才 ack，异常返回 `RECONSUME_LATER` 走阶梯重投。所以即使 MQ 丢消息，最坏结果是延迟，不是丢失——因为真相在 MySQL 里，outbox 可以重放。



### 消费者asr+ocr构建timeline

线程池，配置信号量，线程池，队列来决定

| 2 个视频 | `videotrace.parse.workers:2`（可配） | 产品上的决定：一个实例同时解析 2 个视频                      |
| -------- | ------------------------------------ | ------------------------------------------------------------ |
| 4 条线程 | `workers × 2`                        | **一个视频必须同时跑 2 路**（ASR + 画面），所以 2 个视频 = 4 路 |
| 队列 4   | 也等于线程数                         | 只是兜底，不是给视频排队的                                   |
| 信号量 2 | 也等于 workers                       | 按**视频**发名额，一个视频占 1 个                            |





视频
 ├─ 听 → ASR 段（T0、T1…）
 └─ 看 → 帧（F0…）+ 画面文字（O0…）
        ↓
   证据表 parse_evidence          ← 事实层
        ↓
   时间轴行 parse_timeline        ← 视图层（一段一行，seq 是引用号）
        ↓
   索引：每行的文字 → 向量 / 关键词
        ↓
   问题 → 召回候选行 → 模型作答（可调工具补查）→ 引用 [#seq]
        ↓
   点引用 → 行 → src → 证据编号 / 帧 → 回到原图或原话



听：120s窗，每30s送给asr拿回文字与这一段的起止时间

看：只读视频轨，按照场景分数变化大于阈值（当前是0.4）且间隔超过2s进行抽帧，每窗上限12张，取ffmpeg时间戳，帧上传至minIo



evidance（通过source字段区分ocr，frame，asr结果）存入mysql数据表，frame_index存储图片在minio中的index

```
CREATE TABLE parse_evidence (
    task_id       BIGINT       NOT NULL,
    evidence_id   VARCHAR(32)  NOT NULL,   -- "T0" / "F12" / "O12"
    entry_order   INT UNSIGNED NOT NULL,   -- 在整份证据里的第几条（按时间排）
    source        ENUM('FRAME','OCR','ASR') NOT NULL,
    start_seconds DOUBLE       NOT NULL,
    end_seconds   DOUBLE       NOT NULL,
    frame_index   INT UNSIGNED,            -- 指向 frames[] 的下标，只有画面有
    evidence_text MEDIUMTEXT,              -- 文字，FRAME 为空
    PRIMARY KEY (task_id, evidence_id),
    UNIQUE KEY uk_evidence_order (task_id, entry_order),
    KEY idx_evidence_time (task_id, start_seconds),
    KEY idx_evidence_source_time (task_id, source, start_seconds),
    FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```



按照timeline压成时间行，同时写入章节摘要：

**① 全空兜底** 所有行的文字都是空（纯画面视频）→ 直接给一章：`全片 / 没有可用文字`，不调模型。

**② 分批** 顺着行往下累加，满足任一条件就切一批：

- 跨度到 300 秒
- 字符数到 6000
- 攒到 40 行

每行的文本前面会加一个 `[#17 510.0s]` 这样的标记，让模型知道内容来自哪一行、什么时间。批的边界取“下一行的开始时间”。

**③ 每批写摘要** 一批调一次模型，输出：`summary`（≤600 字）+ `keywords`（3–6 个）。提示词明确“不新增事实”。 输出不合格就换一个 `-repair` 检查点重试一次；还不行 → 用该批原文前 200 字兜底，不让任务失败。

**④ 合并成章** 把各批摘要一起交给模型，合并成章。目标章数是算出来的：

### 4.3 读取：提问 → 检索 → 作答 → 引用

```mermaid
sequenceDiagram
  autonumber
  participant B as 浏览器
  participant P as ParseController
  participant C as ConversationService
  participant R as RetrievalService
  participant X as IndexService
  participant CT as ContextBuilder
  participant A as Agent
  participant D as DeepSeek
  participant DB as MySQL

  B->>P: POST /api/parse-tasks/{id}/ask
  P->>C: ask(task, conversationId, question)
  C->>DB: SELECT conversation FOR UPDATE（同一会话串行）
  C->>C: 社交/视频分流；判定追问；改写检索词；确定 topicStart
  alt 开启 Agent（opt-in）
    C->>A: AgentOrchestrator.ask
    loop 最多 3 轮 / 3 次工具 / 20 s
      A->>D: Plan（只输出 JSON）
      A->>X: 白名单工具（参数由服务端校验）
    end
    A-->>C: 成功答案 或 FALLBACK
  end
  opt Agent 未开启或回退
    C->>R: retrieve(HYBRID_ROUTED)
    R->>X: embedQuery → dense / bm25
    R-->>C: rows + route + trace
    C->>CT: 三层记忆 + 8k 字符拼装
    C->>D: 作答（JSON：answer + citations + needsFrames）
  end
  C->>C: 校验正文 [#n] ↔ citations，且只能是本轮可见行
  C->>DB: 保存 qa_message（+ qa_agent_run.trace_json）
  C-->>B: answer + citations（时间区间 + 原帧 URL）
```

---

### agent运行



![截屏2026-12-14 12.17.13](/Users/luofan/Library/Application Support/typora-user-images/截屏2026-12-14 12.17.13.png)



#### 意图识别怎么做的

**第一层判“是不是在聊视频”**：先用正则识别问候、闲聊、追问接话；只有当规则拿不准——既没有视频指代、也没有事实疑问词——才调一次模型做二选一。这样绝大多数请求零成本，模型只处理灰色区域。 **第二层判“视频问题该怎么查”**：显式时间直接查时间轴；跨章或多章对比走全片检索；说“这段、这章”就选章；问“整体讲了什么”走大纲概览；其余默认选章，选不出来退化成全片。 **第三层是追问改写**：“那它呢”这种，把上一问拼进检索词，继承话题起点。 核心取舍是**规则优先、模型兜底**：意图识别在每次问答的关键路径上，我不想为它付一次模型调用和几百毫秒延迟。



#### agent怎么运行的？

Agent 是一个**有界 ReAct 循环**：每轮模型只输出一个 JSON——要么 `action`（一个工具 + 参数），要么 `final`（答案 + 引用）。Java 负责校验、执行白名单工具、把结果写进状态；下一轮模型看到新增的证据和剩余预算。 循环**只有两个出口**：`final` 通过引用校验就成功返回；任一预算耗尽、或输出修复失败，就回退到 one-shot RAG。 预算默认是 3 轮 Plan、3 次工具、2 张原帧、4 次模型调用、20 秒——所以不存在“转不出来”的循环。

```
while (true) {
  超时？ → 回退
  没有待执行的决策？
    轮数用尽？ → 回退
    调模型 → 解析 JSON
    解析失败？ → 修复一次 → 还失败 → 回退
  是 final？
    校验引用 → 通过 → 成功返回
              → 不通过 → 修复一次 → 还失败 → 回退
  是 action？
    工具不在白名单 → 修复一次 → 回退
    同工具同参数已经调过 → 提示一次；第二次 → 回退
    工具次数/原帧预算不足 → 回退
    执行工具（参数错 → 修复一次）
    结果写进状态（证据行 + 覆盖时间段）→ 下一轮
}
```

final校验：1.正文里的 [#n] 和 citations 数组完全一致（不能只写数组不写正文）；2. 每个行号必须在本轮实际返回过的证据里出现过； 3.答案长度在预算内

agent runtrace：Agent 每次运行都会落一行 `qa_agent_run`：开始前插入 `RUNNING`，结束后更新成 `SUCCEEDED / FALLBACK / FAILED`，带上轮数、工具次数、token、耗时和完整步骤 `trace_json`。回答消息落库后再把 `message_id` 回填到这一行，所以历史接口能按消息把调查过程读回来。前端默认折叠成“调查过程 · 3 轮 · 2 次工具 · 4.2s”，展开能看到每一步的计划、工具和观察，回退的会标出来。



#### 工具调用

每轮提示词里给它三样东西：

**① 工具描述**，写清了每个工具的职责边界：

| 工具           | 描述里的关键句                                         | 什么时候用                   |
| -------------- | ------------------------------------------------------ | ---------------------------- |
| `search`       | “按主题做混合检索……不接受时间范围”                     | 只知道“讲什么”，不知道“在哪” |
| `read_range`   | “按时间精读一个区间”                                   | 已经知道大概在几分钟         |
| `read_chapter` | “读取一章的标题、时段、摘要”                           | 先看目录、判断该去哪章       |
| `read_frames`  | “查看命中行的原始画面……确认图表、颜色、动作或屏幕文字” | 文字不够，要亲眼看           |

**② 调查策略**（系统提示里的固定规则）：

- 单跳事实先 `search` 一次；命中行只有半句话、缺数字/名称/分工，**必须** `read_range` 读前后 1–2 分钟；
- 多部分问题先拆点，逐点确认；
- 不要因为“材料不足”提前收尾；
- 剩余轮数为 0 时不准调工具，直接给 `final`。

**③ 当前状态**：已有哪些证据行、覆盖了哪些时间段、还剩几轮几次工具。模型据此决定“继续查”还是“收尾”。



#### rag怎么做的，rrf融合？

解析时把时间轴行做成两套索引：BGE-M3 向量进 Qdrant，正文进 Lucene 做 BM25。提问时先路由：显式时间直接查时间轴；概览类用大纲加跨章抽样；其余先选 1–2 章。然后在范围内**并行**跑向量和关键词两路检索，各取 12 条，用 RRF 融合，再补上命中行前后的邻居，拼成带时间戳和行号的上下文交给模型。模型只能引用这些行，服务端校验引用后才返回。

RRF 就是把“第几名”换成 `1/(60+名次)` 加起来，两路都靠前的赢；不需要对齐分数，也不需要调权重。



#### 上下文，记忆

最近两轮回答+上一轮引用证据+滚动摘要

**挑 5 轮（首、中、倒数二、末、话题起点）→ 每轮约 99 字按问答长度分配 → 删引用标记 → 覆盖写 500 字；纯字符串处理，不调模型。**











## 5. 数据模型

| 表 | 作用 | 关键约束 |
| --- | --- | --- |
| `media_file` | 内容级媒体记录 | `UNIQUE(identifier)`；`identifier` = 整文件 MD5；`object_key` 指向 MinIO |
| `parse_task` | 一次「内容 × 解析版本」的任务 | `UNIQUE(identifier, parse_version)`；`generation` 单调递增；`timeline` JSON 快照 |
| `parse_outbox` | 待投递消息 | 主键 `task_id`；`sent_at` 为空或 15 min 未确认则重投 |
| `parse_provider_call` | 每个外部调用步骤的检查点 | 主键 `(task_id, step_name)`；`attempts` / `attempt_base` / `response_json` |
| `parse_chapter` / `parse_chapter_section` | 章节与要点 | 主键含 `task_id`，与证据外键关联 |
| `parse_evidence` | 证据行（FRAME/ASR；历史数据可能含 OCR） | `(task_id, evidence_id)`；`entry_order` 唯一；按时间索引 |
| `parse_timeline` | 发布的时间轴行 | `(task_id, generation, seq)`；`src` JSON 记录来源 |
| `parse_index_job` | 索引作业与租约 | `(task_id, generation, index_version)`；`lease_until` |
| `qa_conversation` / `qa_message` | 会话与消息 | 绑定 `task_id + generation`；`turn_no` / `video_turn_no` / `topic_start_turn` |
| `qa_agent_run` | 一次 Agent 运行 | `trace_json`；`message_id` 回答落库后回填 |
| `parse_result_cleanup` | 过期结果的外部清理 | 删除 MinIO/Qdrant 失败可重试 |

**三条不变量（面试可以直接背）：**

1. `media_file.identifier` 全局唯一 → 同一内容永远只有一个 `mediaId`，原片过期后补传仍复用。
2. `parse_task(identifier, parse_version)` 唯一 → 同一内容 + 同一解析版本只有一个任务，重复点击不会重复计费。
3. 所有结果写入都带 `generation` 条件 → 旧消费者/旧索引作业永远写不进新一次执行。

---

## 6. 技术选型总表

| 需求 | 选型 | 主要备选 | 为什么选它 | 代价 / 什么时候该换 |
| --- | --- | --- | --- | --- |
| 大文件暂存与合并 | MinIO `composeObject` | 本地磁盘、S3、直传 | S3 兼容、分片对象可独立清理、支持 5 MiB 分段合并 | 合并后要全量读一遍校验；更大文件应改用 S3 multipart 直传 |
| 上传进度 | Redis Hash + Set + Lua | MySQL、浏览器 IndexedDB | 高频写、TTL 自动回收、Lua 原子续期 | Redis 丢进度需重传（可接受，内容寻址可重建） |
| 异步任务 | RocketMQ + 事务性 outbox | Kafka、RabbitMQ、纯 DB 轮询 | 轻量、支持按版本隔离 topic/group、消费失败可重投 | 运维比 DB 轮询重；单机场景 Kafka 过重 |
| 分布式互斥 | Redisson `RLock` / `RReadWriteLock` | DB 行锁、ZooKeeper | 看门狗续期、可重入、读写锁语义直接可用 | 依赖 Redis；跨机房需换 ETCD/ZK |
| 向量库 | Qdrant | pgvector、Milvus、ES kNN | payload filter（task/generation/kind/chapter）、部署简单、HTTP 接口够用 | 单机 Qdrant 无副本；上量要集群与快照 |
| 关键词检索 | Lucene `ByteBuffersDirectory` + `CJKAnalyzer` + `BM25Similarity` | Elasticsearch、MySQL FULLTEXT | 每任务一个内存索引，零外部依赖、可精确控制 k1/b | 索引在堆内，进程重启要重建；多实例要各建一份 |
| 中文向量 | BGE-M3（1024 维） | OpenAI embedding、bge-large-zh | 中文效果好、可本地跑、无按量费用 | 本机推理占内存/CPU；模型版本变更必须隔离索引 |
| 大模型接入 | Spring AI `ChatClient` + 原生 `HttpClient` | LangChain4j、纯 HTTP | 大纲/问答用 Spring AI 统一消息与多模态；ASR 需要精确控制 multipart/JSON，直接 HTTP 更透明 | Spring AI 的自动重试会和自研重试打架，已显式设为 1 次 |
| Agent 编排 | 自研有界 ReAct | Spring AI Tool Calling、LangChain4j Agent | 预算、白名单、引用校验、trace 都要自己控；不接受框架黑盒循环 | 工具变多后要抽 schema 注册与并行工具调用 |

**一条选型方法论（面试可讲）：**
> 先问「这个组件挂了，用户会看到什么」。能看到降级结果的放派生层（Qdrant/Lucene），不能丢的放 MySQL，能重放/重算的放 Redis/MinIO 临时区。选型不是选最强的，是选**失败模式可接受**的。

---

## 7. 五个贯穿全项目的设计原则

1. **事实与派生分离**：MySQL 存发布结果；Qdrant/Lucene/Redis 都能重建。索引失败只影响「语义召回」，不影响「能不能问」。
2. **幂等优先**：内容 MD5 去重、`(identifier, version)` 唯一键、`(task_id, step)` 检查点、`generation` 栅栏。任何一层重复都不会造成二次计费或脏写。
3. **一切有界**：分片数 ≤410、每窗 ≤12 帧、上下文字符预算、Agent 3 轮/3 工具/2 帧/4 次模型/20 s、入口 10 QPS、出站 2 QPS。
4. **降级不失败**：向量通道挂了还能 BM25/时间直查；Agent 失败回退 one-shot；索引失败仍可问答；摘要失败下一轮重试。
5. **可验证**：每个结论都有证据行号、每次问答有 trace、每次优化有固定题单和 holdout。没有数字的优化不上简历。

---

## 8. 依赖故障矩阵（面试高频）

| 依赖 | 不可用时用户看到什么 | 系统行为 | 恢复后 |
| --- | --- | --- | --- |
| MySQL | 全站 5xx | 无法降级（唯一事实源） | 自动恢复 |
| Redis | 上传 5xx / 解析无法取锁 / 问答限流失败 | 上传会话不可用，需重试；解析消息重投 | 会话过期则重传；任务由 outbox 重投 |
| MinIO | 上传合并失败；解析失败「存储中缺少源视频」 | 任务 FAILED，保留错误原因 | 补传同内容恢复 mediaId 后可 resume |
| RocketMQ | 提交仍返回 202，但任务停在 QUEUED | outbox 每 500 ms 重试；15 min 后重新投递 | 自动补投 |
| DeepSeek | 任务 FAILED 或问答 502 | 每个 step 最多 3 次，1 s/2 s + 抖动，遵循 `Retry-After` | `resume` 复用已成功步骤 |
| BGE-M3 / Qdrant | 问答仍可用，语义召回降级为 BM25/时间直查 | 索引 job 标记 FAILED，可重建 | 页面「重建索引」 |
| FFmpeg / 磁盘 | 任务失败「媒体处理超时 / 解码失败」 | 900 s 超时强制 kill，临时目录清理 | 重试或换源文件 |

**面试官最想听的一句：** 「我不是保证这些依赖不出错，而是保证出错时**已花的钱不重花、已发布的结果不被污染、用户知道下一步该点哪里**。」

---

## 9. 架构层面的 12 个追问

**Q1：为什么不做微服务？**
当前只有一个写入链路和一个读取链路，团队一人、部署单机。拆微服务会引入服务发现、跨服务事务、链路追踪，收益是「独立扩容」——但真正的瓶颈是 FFmpeg CPU 和模型 QPS，不是 Java 服务。等写入和读取的扩容节奏不同（比如问答 QPS 是解析的 100 倍）再拆。

**Q2：多实例部署会出什么问题？**
- 消息：同一 consumer group 竞争消费，天然分摊；`tryLock(identifier, version)` 保证同一视频只有一个实例在跑。
- 重复投递：outbox 每个实例都会扫，可能重复 send；消费端靠锁 + 终态复查 + generation 栅栏兜住。
- 索引：`FOR UPDATE SKIP LOCKED` 租约领取，多实例安全。
- BM25：每个实例各自 warm 一份堆内索引，内存 × 实例数；任务多时要加 LRU（当前 32 个）或换外部索引。
- 会话：MySQL 行锁串行化同一会话，跨实例有效。

**Q3：为什么用 outbox，不直接用 RocketMQ 事务消息？**
事务消息要求生产者实现回查接口，且本地事务与消息状态的一致性仍要自己写。outbox 把「任务落库」和「待发送」放在同一个 MySQL 事务里，发送失败只是 `sent_at` 为空，扫描器会补——实现简单、可观测（一张表就能查积压），代价是多了 500 ms 的投递延迟和一次轮询查询。

**Q4：消息会不会重复？重复了怎么办？**
会（至少一次）。三层兜底：① `(identifier, version)` 唯一键让重复提交复用同一 task；② 消费端 `tryLock` + 终态复查，重复消息直接 return；③ 每个外部调用有 `(task_id, step)` 检查点和 `attempt` 预算，重投复用已成功响应。**残留窗口**：供应商已收到请求、本地还没写检查点时崩溃，会多花一次调用——这是 at-least-once 的固有代价，已在文档里写明。

**Q5：generation 是干什么的？**
每次消费 `begin()` 把 `generation+1` 并置 RUNNING。后续所有写入（任务成功、章节、时间轴、provider 检查点、索引作业）都带 `WHERE generation=? AND status='RUNNING'`。旧消费者即使醒来也写不进去，避免「上一轮失败的结果覆盖这一轮」。

**Q6：解析结果怎么保证原子发布？**
`parse_task` 状态、`chapter_count`、章节/要点/证据、时间轴、索引作业在同一个事务里提交；先 `UPDATE parse_task ... WHERE generation=? AND status='RUNNING'` 拿行锁，成功后再插入子表。任何一步失败整体回滚，不会出现「有章节没时间轴」的半成品。

**Q7：为什么把章节和时间轴分表，而不是全塞进 JSON？**
`parse_task.timeline` 只留概览和帧引用快照；章节/要点/证据/时间轴分行存，才能按 `task_id + seq` 精确回表、按时间范围查询、按 `generation` 清理。代价是读一次问答要多几条 SQL，但都可走主键/时间索引。

**Q8：Qdrant 和 Lucene 的分工？**
Qdrant 负责「语义相近」：问「正则化的作用」能召回「BatchNorm 让每层输入分布稳定」；Lucene 负责「字面精确」：型号、数字、专有名词。RRF 只融合排名不融合分数，避免两种分数量纲不一致。索引都按 `task_id + generation` 过滤，旧代次不会污染新结果。

**Q9：为什么 BM25 放堆内，不放 Elasticsearch？**
单用户、单视频几十到几百行，建索引是毫秒级；引入 ES 要多一个集群和运维面。用 `ByteBuffersDirectory` + `CJKAnalyzer` 足够，且能精确设 `k1=1.2 / b=0.75` 做对照实验。代价是重启后首次查询要 warm，已用 `Bm25IndexCache`（LRU 32）缓解。

**Q10：成本怎么控？**
四个闸门：① 内容 + 版本去重，重复点击 0 成本；② 每步 3 次上限 + 全局出站令牌桶（4 容量 / 2 QPS）；③ 检查点复用，resume 不重花；④ Agent 默认关闭，实测 token 是 one-shot 的 2.3 倍，只有多跳题才值得开。**诚实的结论**：Agent 目前是 opt-in，不是默认。

**Q11：可观测性做了什么？**
- 任务级：`queue_ms` / `elapsed_ms` / `attempts` / `generation` / 错误原因。
- 调用级：`parse_provider_call` 记录每步尝试次数与成功响应。
- 问答级：`Trace`（route、dense/bm25、embeddingMs、上下文各段字符、token）+ `qa_agent_run.trace_json`。
- 评测级：固定题单 + 冻结输入 + 指标脚本，结果落在 `docs/evidence/`。

**Q12：如果重做，你会改什么？**
1. 上传改**预签名直传**，服务端不转发字节，省带宽和内存。
2. 校验从「合并后全量读」改成**边合并边算**或分片 Merkle，减少一次 2 GiB IO。
3. Agent 的跨章/全局能力是短板（60 题里 global 0/2），应该做**分层规划**（先列子问题再分配预算），而不是继续加轮数。
4. 索引任务目前单线程，长视频索引会排队；可按 `task_id` 分片并行 embed。

---

## 10. 一页纸背下来（口述版，约 90 秒）

> VideoTrace 是一个长视频理解 Agent 平台。用户上传视频后，系统把它拆成两条证据流：语音按 30 秒分段做 ASR，画面按镜头变化抽帧，所有证据都保留原视频时间；画面在问答需要时按需读取原帧。解析是异步的：提交时在同一个事务里写任务和 outbox，由 RocketMQ 投递，消费端用 Redisson 锁和 generation 栅栏保证同一视频只跑一次、旧执行写不进新结果。时间轴按 300 秒批次摘要合并成 3–15 章大纲，证据、时间轴、大纲和索引作业最后原子发布。
>
> 问答侧先把问题路由到「显式时间 / 单章 / 全片」，用 BGE-M3 dense 和 Lucene BM25 双路召回，RRF 融合后扩邻行，再拼三层记忆（最近两轮、上一轮引用按 seq 回表、滚动摘要）交给模型。模型必须输出 `[#n]` 和 citations 数组，服务端双向校验，所以每个结论都能跳回原片。
>
> 我额外做了有界 ReAct：模型只能在四个只读工具里选，服务端限 3 轮、3 次工具、2 张原帧、20 秒，失败回退 one-shot。60 题评测里 Agent 正确率 +13.3pp 但 McNemar p≈0.125 未达显著、成本 2.3 倍，所以默认关闭、opt-in。检索侧 56 道可排名题上全片混合 Recall@10 0.914，但线上默认的选章路由只有 0.869——这个差距就是我保留全片回退的原因。
