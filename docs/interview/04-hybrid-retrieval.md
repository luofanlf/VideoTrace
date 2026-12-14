# 04 混合检索、章节路由与离线评测

> **电梯陈述（30 秒）**：timeline 解析发布时在同一个事务里写一条索引作业（legacy 不建索引），后台按租约建两种索引：Qdrant 里存 BGE-M3 的 1024 维 dense 向量，Lucene 里建 CJK 分词的 BM25 内存索引，两边都按 `task_id + generation` 隔离。问答时先用规则把问题路由到「显式时间 / 单章 / 全片」，再两路各取前 12，用 RRF（k=60）融合、扩邻行到 12 行。56 道可排名题上，全片混合的 Recall@10 是 0.914，但线上默认的选章路由只有 0.869——这个差距就是我保留全片回退的原因。

对应简历条目：

> 混合检索与评测：实现 BGE-M3 dense + Lucene BM25 + RRF 混合检索，支持全片检索、章节路由和显式时间查询；在构建的56 题 retrieval-only 评测集上， Recall@10 0.914、MRR@10 0.783、nDCG@10 0.748。

> ⚠️ **先纠一个数**：仓库里的 56 题结果中，`HYBRID_GLOBAL` 的 MRR@10 是 **0.683**，不是 0.783；0.748 的 nDCG 确实对应 `HYBRID_GLOBAL`。0.783 在 `docs/evidence/` 里找不到出处（20 题报告里全片混合的 MRR 是 0.798）。面试前务必改成 0.683，否则被要求打开报告会对不上。详见 §5.4。

---

## 1. 链路

### 1.1 建索引（发布后异步）

```
发布事务：INSERT parse_index_job(task_id, generation, index_version)
  └─ IndexService 每 2 s 轮询
       ├─ claim()：FOR UPDATE SKIP LOCKED，lease_until = now+120s，attempt+1
       ├─ Bm25IndexCache.warm(task, generation)：从 MySQL 读时间轴 + 章节，建堆内 Lucene
       ├─ 组装 Qdrant items：
       │    ├─ chapter：title + summary + keywords（seq=chapterIndex）
       │    └─ timeline：每行文本（seq=行号，chapter_index=所属章）
       ├─ qdrant.prepare()：建集合 / 校验维度 / 建 payload 索引
       ├─ 每 32 条一批：
       │    ├─ existingHashes(ids)：读已有 text_hash
       │    ├─ 只对缺失/变化的文本 embed（Redis 查询缓存另算）
       │    └─ upsert（UUIDv5 确定性 ID）
       ├─ finish(READY)
       └─ deleteOlder(task, generation)：删掉旧代次的点
```

**为什么快照式重建而不是增量更新**：一次解析的结果是「整代」发布的，增量更新要处理「新增/删除/文本变化」三类 diff；按 `generation` 重建 + 删除旧代次更简单，且查询永远只看当前代次。

### 1.2 查询（一次 `/ask` 的检索部分）

```
问题 → RetrievalService.retrieve()
  ├─ 显式时间正则命中？→ 直接 timeline.at(秒) → EXPLICIT_TIME（不走向量）
  ├─ route = RetrievalRoute.intent(问题)
  │    ├─ GLOBAL_SUMMARY（总结/全片概览）
  │    ├─ CROSS_CHAPTER（跨章/多章对比/串联）
  │    ├─ CHAPTERS（“这一章/第 N 章”）
  │    └─ 其他 → CHAPTERS（默认）
  ├─ 若 CHAPTERS：
  │    ├─ lexicalChapters：标题/摘要/关键词 bigram 重叠 + 关键词命中
  │    ├─ dense(chapter)：查询向量对章节向量 top3（score_threshold=0.40）
  │    ├─ fuse(byVector, byText) → 取前 2 章
  │    └─ 选不出 → GLOBAL_FALLBACK
  ├─ 并行取候选：
  │    ├─ dense(timeline)：top12，payload filter(task_id, generation, kind, chapter_index∈scope)
  │    └─ bm25(timeline)：top12，可选章节范围（时间 ±5 s 容差）
  ├─ fuse(dense, bm25)：RRF，k=60
  ├─ 核心前 8 行 + 每行前后邻行 → 最多 12 行
  ├─ GLOBAL_SUMMARY → summaryRows：按章均匀抽样，每章取 1–2 行
  └─ 结果为空且选了章 → 回退到所选章的时间区间取样
```

### 1.3 关键参数

| 参数 | 值 | 位置 | 含义 |
| --- | --- | --- | --- |
| 向量维度 | 1024 | `VT_EMBEDDING_DIM` | BGE-M3 |
| 距离 | Cosine | `QdrantIndex.prepare` | 归一化向量 |
| 章节阈值 | 0.40 | `videotrace.qa.chapter-threshold` | 低于此分的章不参与 |
| 时间轴召回 | top12 | `RetrievalService` | 两路各 12 |
| 章选择 | top2 | 同上 | 最多两章 |
| RRF k | 60 | `fuse` | `1/(60+rank)` |
| 上下文行数 | ≤12 | `ContextBuilder` | 前 8 + 邻行 |
| BM25 k1/b | 1.2 / 0.75 | `VT_BM25_K1/B` | Lucene 默认附近 |
| 行文本上限 | 1000 码点 | `IndexService.trim` | 向量输入 |

---

## 2. 数据流转

### 2.1 一条时间轴行怎么变成两个索引

```
MySQL parse_timeline: {seq, start, end, text, src}
        │
        ├─► Lucene doc: {seq(stored), chapter(int point), start/end(double point), text(TextField)}
        │      analyzer=CJKAnalyzer, similarity=BM25Similarity(k1,b)
        │
        └─► Qdrant point:
               id   = UUIDv5("urn:videotrace:{task}:{gen}:timeline:{seq}")
               vector = BGE-M3(text, 前 1000 码点)
               payload = {task_id, generation, kind:"timeline", seq, chapter_index,
                          start_seconds, end_seconds, text_hash, embedding_model, vector_space}
```

**为什么用确定性 UUIDv5**：同一行重复建索引时 ID 不变，`upsert` 天然幂等；`text_hash` 相同就跳过 embed，省一次向量调用。

### 2.2 版本隔离的四层

| 层 | 版本来源 | 作用 |
| --- | --- | --- |
| `vectorSpace` | embedding URL + model + revision + dim + 文本裁剪规则 | 换模型 = 换向量空间，旧向量不能混用 |
| `collection` | `prefix + "_" + vectorSpace[0:16]` | 不同向量空间落到不同集合 |
| `index_version` | `vectorSpace + qdrant URL + collection + "cjk" + k1 + b` | 换 BM25 参数也要重建 |
| review/point filter | `task_id + generation` | 旧代次的点不会被新结果查到 |

---

## 3. 技术选型与思考

| 决策点 | 选择 | 备选 | 为什么 | 代价 |
| --- | --- | --- | --- | --- |
| 向量库 | Qdrant | pgvector、Milvus、ES kNN | payload filter 强、单机部署简单、HTTP 够用 | 无副本；上量要集群 |
| 关键词 | Lucene 堆内 | ES、MySQL FULLTEXT | 零外部依赖、可精确设 k1/b、每任务独立索引 | 重启要 warm；多实例内存 ×N |
| 中文分词 | `CJKAnalyzer`（二元组） | SmartChinese、jieba | 无需词典、对专有名词/新词不敏感、和 BM25 天然匹配 | 索引体积大、语义弱 |
| 融合 | RRF | 加权分数和、学习排序 | 两路分数量纲不同（cosine vs BM25），没法直接加权；RRF 只用排名 | 丢掉分数间距信息 |
| 路由 | 规则/正则 | LLM 分类、few-shot | 零额外调用、可解释、可测试 | 覆盖有限，跨章表达容易误判 |
| 向量模型 | BGE-M3 dense | OpenAI、bge-large-zh | 中文好、本地可跑、无按量费用 | 只用了 dense，没用 sparse/ColBERT |
| 重排 | 无（扩邻行代替） | cross-encoder、LLM rerank | 延迟和成本；邻行补上下文已能覆盖大部分单跳题 | 精度上限受限 |

### 3.1 为什么 RRF 的 k 是 60

RRF 分数是 `Σ 1/(k + rank)`。k 越小，头部排名差距越大（第 1 名 1/61，第 2 名 1/62，几乎一样）；k 越大，各名次越接近，融合越"平"。60 是文献里的常用默认值，实际效果是：**两路都进前 10 的条目明显占优，单路第一但另一路没召回的条目不会被过度放大**。我没有在本题集上系统地扫 k，这是一个可以补的实验。

### 3.2 为什么需要章节路由

全片检索对 32 分钟、66 行的视频没问题；但对 2 小时、几百行的视频，全片 top12 会被"到处都提了一点"的行占满，真正集中在某一章的证据反而被稀释。路由把候选缩小到 2 章，理论上能提高精度。

**但评测结果打了脸**：60 题里路由的 R@10（0.869）低于全片（0.914），跨章题尤其明显。原因是规则路由会漏掉"需要三章"的问题（Q14），而 top2 的硬上限把第一章过滤掉了。修复是：显式识别跨章表达（`MULTIPLE_SECTIONS`/`SHIFT_SCOPE`/`comparesDifferentChapters`）直接走全片；选章失败也回退全片。修复后 Q14 的 05:32–05:37 从落榜升到第 2，三处证据都保留。

### 3.3 为什么不用 BGE-M3 的 sparse / ColBERT

BGE-M3 支持 dense + sparse + multi-vector 三路，但：
- Ollama 的 `/v1/embeddings` 只返回 dense；sparse/ColBERT 要额外推理服务。
- 已有 Lucene BM25 承担"字面精确"，再叠一路 sparse 的边际收益未验证。
- ColBERT 的存储和延迟成本高，单机场景不值得。

**面试时这么说**：「我用的是 BGE-M3 的 dense 能力，字面匹配交给 Lucene BM25——这等价于用工程手段拿到了混合检索的大部分收益，但没有用模型的三路输出。」

### 3.4 为什么不做 rerank

Cross-encoder 重排能提升精度，但每题要多一次模型调用（延迟 + 成本），而且当前评测显示主要瓶颈是**召回不全**（R@10 0.87–0.91）而不是**排序不精**（MRR 0.68）。先修召回（路由回退、邻行扩展），再考虑重排。

---

## 4. 边界情况与失败处理

| 场景 | 系统行为 | 说明 |
| --- | --- | --- |
| 索引还没 READY | dense 关闭，只走 BM25/时间直查 | `useDense = status == READY` |
| 向量服务挂 | `attempt("embedding")` 返回空 → `dense=false` | 不抛错，降级 |
| Qdrant 挂 | dense 通道 `attempt` 捕获异常 → 空 | 同上 |
| BM25 warm 失败 | 该通道返回 null → `bm25=false` | 仍有 dense |
| 两路都不可用 | rows 为空且 `!bm25 && !dense` → 503「检索暂时不可用」 | 不返回空答案冒充"没有" |
| 索引 job FAILED | 页面显示「重建索引」，问答仍可用 BM25 | 派生数据可重建 |
| 换 embedding 模型 | `vectorSpace` 变 → 新集合 + 新 index_version | 旧索引不污染 |
| 重复建索引 | UUIDv5 + `text_hash` 跳过 | 幂等 |
| 旧代次残留点 | `deleteOlder(generation)`；失败只记 warn | 查询按 generation 过滤，残留无害 |
| 行文本为空 | 建索引时跳过 | 没有可检索内容 |
| 行文本超长 | 截前 1000 码点 | 控制向量输入 |
| 显式时间越界 | `timeline.at` 返回空 → 走"没有片段"提示 | 不报 500 |
| 选章为空 | `GLOBAL_FALLBACK` | 路由失败不阻断 |
| 选章后召回为空 | 用所选章的时间区间取样（≤12 行） | `timeFallback=true` |
| 查询向量缓存脏 | 校验维度 + 有限值，不合法则重新 embed | 1 h TTL |
| 章节边界恰好在两章之间 | `ContextBuilder` 把两章大纲都给模型 | 避免"边界归属"误导 |

---

## 5. 评测：怎么证明检索真的有效

### 5.1 数据集

- 素材：李宏毅《Transformer（上）》，32 分 48 秒，冻结字幕导入成 66 行时间轴、3 章。
- 题单：60 题，人工标注「必需证据」的时间区间和参考答案。
- 可排名题：排除 2 道 unanswerable、2 道 explicit_time，剩 **56 道**。
- 分 split：dev 26 / holdout 30（后 30 题是新写的，用来防过拟合）。

### 5.2 指标口径

| 指标 | 定义 | 为什么需要 |
| --- | --- | --- |
| Recall@10 | 前 10 命中覆盖的标注证据比例，按题平均 | 衡量「找不找得到」 |
| MRR@10 | 首条命中排名的倒数，按题平均 | 衡量「第一条对不对」 |
| nDCG@10 | 按相关性加权的排名折扣 | 衡量「整体排序质量」 |
| Context P/R | 扩邻行后的最终 12 行 | 衡量「真正喂给模型的材料」 |
| 全部证据覆盖 | 该题所有标注证据是否都被召回 | 多证据题的硬指标 |

命中判定：按**时间区间相交**，不是按文本相似度——这样不会因为措辞不同误判。

### 5.3 结果（56 题）

| 模式 | P@10 | R@10 | MRR@10 | nDCG@10 | 全部证据覆盖 |
| --- | ---: | ---: | ---: | ---: | ---: |
| HYBRID_GLOBAL | 0.139 | **0.914** | 0.683 | **0.748** | 85.7% |
| HYBRID_ROUTED | 0.136 | 0.869 | 0.640 | 0.711 | 78.6% |
| DENSE_ONLY | 0.138 | 0.874 | **0.721** | 0.776 | 85.7% |
| BM25_ONLY | 0.113 | 0.765 | 0.571 | 0.601 | 78.6% |

分 split：

| split | 模式 | R@10 | MRR@10 | nDCG@10 |
| --- | --- | ---: | ---: | ---: |
| dev 26 | HYBRID_GLOBAL | 0.930 | 0.711 | 0.821 |
| dev 26 | HYBRID_ROUTED | 0.910 | 0.687 | 0.810 |
| holdout 30 | HYBRID_GLOBAL | 0.900 | 0.659 | 0.684 |
| holdout 30 | HYBRID_ROUTED | 0.833 | 0.598 | 0.625 |

### 5.4 怎么读这些数（面试重点）

1. **P@10 只有 0.11–0.14 是设计结果**：最终上下文是 12 行，命中 gold 的只有 1–3 行，其余是邻行。用 P@10 评价这个系统会得出「很烂」的错误结论。
2. **全片混合的 R@10 最高（0.914），但线上默认是路由（0.869）**：这不是矛盾，是取舍——路由为长视频省成本，代价是跨章题掉点。所以路由里加了「跨章/总结 → 全片」的显式规则和失败回退。
3. **DENSE 的 MRR/nDCG 最高，R@10 略低**：说明向量「第一条更准」，混合「找得更全」。两个目标不同，不能只报一个。
4. **holdout 明显低于 dev**：30 道新题 R@10 0.90/0.833，说明 20 题时代的「100%」是过拟合，不能外推。**敢报 holdout 的数字，比报 100% 更可信。**
5. **和简历的差异**：简历写 MRR 0.783，报告里是 0.683。0.783 很可能是把 20 题报告的 0.798 或其他运行记混了。**建议改成「全片混合 R@10 0.914 / MRR@10 0.683 / nDCG@10 0.748；线上默认路由 R@10 0.869」**，这样既准确又能带出「我为什么保留全片回退」的故事。

### 5.5 评测方法本身的可信度

- 题单、字幕、章节都有 SHA-256 冻结，换机器可复现。
- 检索只走 `/retrieve` 调试端点，不经过作答模型，排除生成波动。
- 同一 task、同一 index_version、同一批参数对比四组。
- 局限：**单视频、单领域（机器学习课程）**，56 题里 35 道是 single_hop；跨视频 holdout 还没做。面试被问「这个结论能推广吗」，答「不能，只有一个视频，下一步是跨视频」。

---

## 6. 面试可能问到的问题

### 6.1 基础

**Q1：为什么要混合检索，只用向量不行吗？**
向量擅长语义相近（「正则化」≈「让每层输入分布稳定」），BM25 擅长字面精确（型号、数字、专有名词、「Add & Norm」这种符号）。评测里 BM25 单独 R@10 只有 0.765，向量 0.874，混合 0.914——两者互补。

**Q2：RRF 公式是什么？为什么不用加权分数？**
`score(d) = Σ_i 1/(k + rank_i(d))`，k=60。cosine 在 [-1,1]、BM25 无上界，直接加权要先归一化，而归一化对每道题的分布敏感；RRF 只用排名，天然免归一化，且对单路异常分数鲁棒。

**Q3：k=60 怎么来的？**
文献默认值。k 小 → 头部差异大；k 大 → 融合更平。我没在本题集上扫参，这是一个可补的实验（面试时主动说「没调过」，比假装调过安全）。

**Q4：Recall@10、MRR、nDCG 的区别？**
Recall 看「找全没有」，MRR 看「第一条多快命中」，nDCG 看「整个列表的排序质量（带位置折扣）」。三者会打架：DENSE 的 MRR 最高但 R@10 不是最高。

**Q5：为什么章节路由反而掉点？**
规则路由对「跨三章」的表达覆盖不足，top2 硬上限又把必需章过滤掉。修复是显式跨章识别 + 全片回退；这也说明**路由的收益依赖问题分布**，不能无脑开。

**Q6：显式时间查询为什么要单独一条路？**
「47:00 讲了什么」用向量检索是浪费且不准：时间轴行本身有精确时间，直接 `WHERE start <= t < end` 就能定位。这条路径也不依赖索引，索引没建好也能用。

### 6.2 深挖

**Q7：中文为什么用 CJKAnalyzer，不用 jieba？**
CJKAnalyzer 是二元组切分，不需要词典，对「Add & Norm」「BGE-M3」这类新词/符号更稳；代价是索引大、语义弱。BM25 的职责是字面匹配，二元组够用；语义交给 dense。

**Q8：向量集合怎么隔离不同任务和代次？**
payload 里存 `task_id/generation/kind/chapter_index`，查询用 `must` filter；集合按 vectorSpace 分（换模型换集合）。删除按 generation 做 range filter。

**Q9：为什么用 UUIDv5 而不是自增 ID？**
同一 `(task, generation, kind, seq)` 永远映射到同一个 UUID，重复建索引是幂等 upsert；自增 ID 会产生重复点。

**Q10：索引任务怎么防多实例重复建？**
`SELECT ... FOR UPDATE SKIP LOCKED` 领任务，`lease_until=now+120s`；每批写入前 `renew`，租约过期可被其他实例接管；`writeCurrent` 在事务里锁住 `parse_task` 行，防止「结果过期清理」和「最后一批 upsert」竞争。

**Q11：换 embedding 模型会发生什么？**
`vectorSpace` 变 → collection 名变 → `index_version` 变 → 旧 job 不再匹配，`discover()` 会为新版本建 job；旧集合不会被查询，过期任务清理时按前缀删。**不会出现「新查询向量查旧空间」的错配。**

**Q12：查询向量缓存为什么安全？**
key 含 `vectorSpace + 问题哈希`，值会校验维度与有限值；TTL 1 h。换模型后 key 变，不会命中旧缓存。

**Q13：BM25 的章节过滤为什么有 ±5 秒容差？**
时间轴行可能与章节边界有毫秒级偏差（浮点/取整），严格 `start>=ch.start && end<=ch.end` 会漏掉边界行。±5 秒是工程容差，不改变语义。

**Q14：为什么扩邻行？**
30 秒的行经常只有半句话，命中行本身不足以回答（「这个模型」指代上一行）。评测里 Q06 只拿到 #31 时答成「材料没给模型名」，补 #32 后就对了。邻行是「便宜的上下文扩展」，比 rerank 更直接解决「证据不完整」。

**Q15：上下文最多 12 行，会不会不够跨章题？**
会。这是 Agent 想解决的问题（多轮补查），但 Agent 在跨章/全局题上也没赢（60 题 global 0/2）。当前结论：**12 行对单跳够用，对跨章不够；要么加预算，要么做分层规划**，不是简单调大。

### 6.3 反例与缺陷

**Q16：这套检索最大的问题？**
只有一个视频、一个领域、56 道题，holdout 只有 30 道；跨视频泛化没验证。另外路由是手写正则，维护成本高、覆盖有限。生产应该用「小模型分类 + 规则兜底」，或者直接全片 + 更强的 rerank。

**Q17：为什么 P@10 这么低还不优化？**
因为 P@10 不是目标：系统最终只喂 12 行，其中大部分是邻行。真正该看的是「gold 是否在这 12 行里」（Context R 0.84–0.90）和「答案是否正确」（60 题 A/B/C）。优化 P@10 会诱导把上下文缩到 1–2 行，反而伤害回答。

**Q18：如果 Qdrant 挂了，问答还能用吗？**
能。dense 通道降级，BM25 + 时间直查仍可用；如果 BM25 也不可用（比如刚重启还没 warm），才返回 503。这个降级是显式设计的，不是碰巧。

**Q19：索引一致性怎么保证？**
发布事务写 job，job 里带 generation；建索引只读该代次；查询按 generation 过滤；旧代次最后删。中途失败 job 置 FAILED，页面可重建。**最终一致，不是强一致**——问答在索引 READY 前会降级。

### 6.4 系统设计延伸

**Q20：如何支持 10 小时视频？**
① 行数从几百涨到几千，Qdrant 要 HNSW 参数调优、可能需要分片；② BM25 堆内索引会变大，要换外部索引或分片；③ 路由更重要（全片 top12 会被稀释）；④ 索引构建要并行 embed + 断点续传。

**Q21：如何做跨视频检索？**
当前所有查询都带 `task_id` 过滤。跨视频要加「视频级元数据」（标题、时长、主题）做两级检索：先选视频，再选片段；或者建全局集合 + 按 task 过滤。前者更省，后者更灵活。

**Q22：怎么继续提升召回？**
按性价比排序：① 跨视频 holdout 验证；② 用 BGE-M3 的 sparse 替代/补充 BM25；③ cross-encoder 重排 top50；④ 查询改写（同义词、指代消解）；⑤ 分层摘要索引（章级 + 行级）。每一步都要在固定题单上对照，不能凭感觉。

---

## 7. 代码与证据索引

| 内容 | 位置 |
| --- | --- |
| 检索与路由 | `server/src/main/java/com/videotrace/parse/RetrievalService.java`、`RetrievalRoute.java` |
| 索引生命周期 | `IndexService.java`、`IndexJobs.java` |
| Qdrant | `QdrantIndex.java`、`IndexSettings.java` |
| Lucene BM25 | `LuceneBm25Index.java`、`Bm25IndexCache.java` |
| 查询向量缓存 | `IndexService.embedQuery` |
| 56 题指标 | `docs/evidence/qa-benchmark-60/report.md` §五 |
| 20 题对照 | `docs/evidence/bge-m3-transformer-zh/report.md` |
| 路由修复复测 | `docs/evidence/bge-m3-transformer-zh/routing-v2/report.md` |
| 评测脚本 | `scripts/eval-retrieval-60.py` |
