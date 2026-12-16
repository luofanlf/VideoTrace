# 时间轴 + 大纲 + 三步检索：架构评审与 Codex 实施单

> 评审日期：2026-12-01  
> 评审对象：`timeline` 单产物 + 大纲派生 + 三步在线检索方案  
> 2026-12-16：legacy 报告已移除，本文有关 legacy 冻结保留、OCR 和章节 Writer/Critic 的内容是当时的实施方案。当前只运行 timeline 链路，最新说明见[README](../README.md)。

> 结论：方向正确，但当前项目应“旁路新增”，不要按字面重写。v1 同时做 ASR-only timeline，以及 BGE-M3 + Qdrant 向量索引 + Lucene BM25 关键词索引；legacy 报告冻结保留。  
> 本轮实施范围为 Phase 0–1。普通问题先选章，全片总结和跨章综合直接做全片混合检索，显式时刻优先直查时间轴。四组检索对照见 §7.3。

## 0. 先给结论

这套架构值得做，尤其是这两条判断：

1. **最贵的操作必须落在最小的集合上。** 回看原始帧是唯一把图像 token 放进上下文的步骤，必须只在文本材料不足时发生。
2. **timeline 每行必须有 `start/end + src`。** 没有可回查的时间与来源，系统就退化成普通文档问答。

但按字面改，会在三个地方踩空：

- **当前 ASR 没有句子级时间。** [DeepSeekAsr](../server/src/main/java/com/videotrace/parse/DeepSeekAsr.java) 每 30 秒发一个请求，响应只有一个 `text`，整段起止时间就是这 30 秒。强行按 10 秒切会把同一段文字重复到多个窗口，或者伪造时间。
- **当前“章”不是语义大纲。** [DeepSeekReports](../server/src/main/java/com/videotrace/parse/DeepSeekReports.java) 按 120 秒固定窗口一章，写手 + Critic 逐窗生成。2 小时视频会得到约 60 章，标题匹配并没有把候选集真正缩到 1~2 章。
- **append-only 不等于边上传边问。** 当前上传完成、拿到整文件 MD5 后才建解析任务。即使 timeline 边解析边追加，step 1 仍需要大纲；大纲需要全片 timeline。真正做到“边写边问”要额外做部分大纲或降级检索，不是加一个 `INSERT` 就有的。

所以我的建议是：

| 动作 | 内容 |
| --- | --- |
| **保留** | 双路解析、FFmpeg 抽帧、ASR、任务 generation 栅栏、`parse_provider_call` 检查点、Redis 令牌桶、MinIO 原帧、`parse_evidence`、legacy 报告路径 |
| **新增** | `parse_timeline` 服务表、`TimelineAssembler`、`TimelineStore`、`OutlineGenerator`、`EmbeddingClient`、`QdrantIndex`、`LuceneBm25Index`、`IndexService`、`RetrievalService`、`QaService`、`AskPanel` |
| **改造** | `ParseWorker` 增加 timeline 分支；`TaskStore` 增加一次事务发布；`ChapterStore` 让 `parse_chapter` 承载大纲；`ParseController` 增加问答；`DeepSeekSettings` 增加 pipeline 版本 |
| **暂缓** | VLM 帧描述、变点 + 最大间隔兜底、append-only 可见、删除报告、CLIP 图像向量、reranker |

一句话：**把 `parse_timeline` 当成在线服务唯一的读模型，而不是数据库里唯一的表。** 这样就是“一个读模型、一个 Qdrant 向量索引 + 一个 Lucene BM25 索引、一份大纲”；原始证据、原帧、旧报告都保留，只是不再进入在线主路径。

## 1. 提案与当前实现的对照

| 提案组件 | 当前实现 | 评审结论 |
| --- | --- | --- |
| 抽帧时做变点检测 | [MediaExtractor](../server/src/main/java/com/videotrace/parse/MediaExtractor.java) 已有 `eq(n,0)+gt(scene,0.4)*gte(t-prev_selected_t,2)`，首帧必留，每 120 秒窗最多 12 帧 | **已经存在，不要新建场景检测组件。** Phase 2 再加“最大间隔兜底”即可 |
| 每帧一句 VLM 描述 | [DeepSeekOcr](../server/src/main/java/com/videotrace/parse/DeepSeekOcr.java) 每批 4 帧，只返回 `text` | **扩成 description + text，复用 4 帧批次。** 不要一帧一次调用 |
| ASR 句子 + 时间 | `DeepSeekAsr` 每 30 秒一个 chunk，只有整段 `text` | **最大缺口。** v1 用源时间，不伪造句子时间 |
| 按 10 秒窗口压成一行 | 无 | **新增 `TimelineAssembler`。** 10 秒是目标，不是硬切 |
| 唯一产物 `timeline[]` | [parse_evidence](../server/src/main/resources/db/migration/V4__publish_chapters_and_evidence.sql) 按 F/O/T 分行；`parse_task.timeline` 是 JSON 快照 | **新增 `parse_timeline` 作为服务读模型；raw evidence 保留** |
| 分批摘要 → 拼大纲 | 每 120 秒窗 writer + Critic + 分层 overview | **新增两段式 `OutlineGenerator`。** `parse_chapter` 复用为大纲表；Critic 不进在线路径 |
| 索引直接建在 timeline 上 | 无 | **Qdrant 向量索引 + Lucene BM25 关键词索引，RRF 融合。** 向量负责同义改写，BM25 负责数字/专名/短词 |
| 三步在线 | 尚未实现 | **新增 `RetrievalService` + `QaService`。** step 1/2 不调用 LLM，但会调用一次 query embedding |
| append-only、边写边问 | 成功时一个事务一次性发布 | **schema 预留 generation/seq；v1 仍一次性发布** |
| 报告可砍，只留大纲 | overview + chapters + sections 已实现 | **legacy 报告冻结保留；timeline 任务 `report=null`，不删旧路径** |

当前项目已经有不少“贵的东西”是现成的：任务去重、Redisson 锁、执行代次、发布事务、外呼检查点、重试与限流。**这些不要重写。** 新架构应该接在它们后面，而不是另起一套任务系统。

## 2. 必须修正的八个判断

### 2.1 timeline 是 serving artifact，不是唯一存储

“一个产物”应该理解为：**在线检索和引用只读一个模型**。不是把原帧、ASR 原文、OCR 原文都删掉。

建议保留三层：

| 层 | 存什么 | 谁读 |
| --- | --- | --- |
| `parse_timeline` | 合并后的 10 秒级/源级行：`start/end/text/src` | 在线 step 2、引用、索引 |
| `parse_evidence` | 原始 F/O/T 证据，带精确时间和帧下标 | 审计、legacy 报告、补帧解析 |
| `parse_chapter` | 大纲：title/summary/keywords/start/end | 在线 step 1、页面大纲 |
| `parse_task.timeline` | 任务快照：duration/frames/report 元数据 | 旧接口、帧 URL |
| MinIO | 原视频、JPEG | 补帧、原图回看 |

`parse_timeline.src` 不能只写 `["ASR","FRAME"]` 这种类型标签。它必须能解析到具体证据：

```json
[
  {"type": "ASR", "id": "T8"},
  {"type": "FRAME", "id": "F12", "frameIndex": 12},
  {"type": "OCR", "id": "O12", "frameIndex": 12}
]
```

否则“引用可回查”只是口号。`src` 里的 ID 来自 [VideoContext](../server/src/main/java/com/videotrace/parse/VideoContext.java) 已经生成的 `T/F/O` 编号；frameIndex 用于从任务快照的 `frames[]` 取 JPEG。

### 2.2 10 秒是目标，不是硬切；不要伪造 ASR 句子时间

当前 `DeepSeekAsr` 的 30 秒 chunk 是没有句子边界的。v1 建议采用**源驱动**的 timeline：

- 一条 ASR chunk（30 秒）就是一行，`start/end` 用真实 chunk 时间；
- 落在这 30 秒内的帧描述 / OCR 并入这一行，不再单独切 10 秒；
- 没有语音的静默段，按帧时间每 10 秒左右一行；
- 永远不把同一段 ASR 文本复制到多个窗口来“凑 10 秒”。

2 小时连续语音约产生 240 条 ASR 行，静默段还可能产生帧行。时间定位可以命中覆盖 47:00 的片段；句内具体秒数取决于源 ASR 的时间粒度。

如果 eval 发现定位误差不可接受，再按顺序尝试：

1. 按标点把 ASR 文本切成句子，按字符数比例分配时间，标记 `timePrecision=approx`；
2. 换支持词级/句级时间戳的 ASR 服务；
3. 保留 30 秒块，但把“精确时间”作为单独字段，不参与检索排序。

不要在第一步就做 1。它看起来最便宜，但会让“第 47 分钟”看起来精确、实际不可信。

### 2.3 step 1 不能靠 LLM；标题也不够

大纲通常 10~20 章。让模型读标题选章，会带来三个问题：

- 成本顺序被破坏：最便宜的定位步骤反而变成一次模型调用；
- 延迟增加；在线首字时间变差；
- 不确定性：同一问题两次可能选不同章。

v1 用确定性匹配 **+ 向量路由**：

- 显式时间直接查 MySQL 时间轴，以 `start_seconds <= t AND end_seconds > t` 找到覆盖目标的行；可补邻居。空洞或越界返回证据不足。本路径不计算向量。
- 把问题 embed 一次，在章节向量里搜 top 3；再和标题/关键词的确定性分数融合；
- 排序：标题精确包含 > 关键词命中 > 章节向量相似度 > 标题/摘要二元组重合；
- 取 top 2；没有命中就走全 timeline fallback，不要让模型“猜一章”。

关键词放在 `parse_chapter.keywords`，由大纲生成时顺带产出。它不增加一次模型调用，只是让 step 1 多一个便宜信号。向量路由也不调用 LLM，只调用一次 embedding API。

### 2.4 append-only 不等于边上传边问

当前上传协议是分片上传，完成后合并、校验整文件 MD5，再点“开始解析”。解析开始时源文件已经在 MinIO 完整存在。所以 timeline append-only 最多带来：

- **边解析边可问**：解析到第 30 分钟时，可以问前 30 分钟；
- 不是**边上传边可问**：上传还没完成时，FFmpeg 和 ffprobe 没有完整容器可读。

而“边解析边可问”还缺一块：step 1 需要大纲，大纲需要全片 timeline。部分可问只有三种做法：

1. 只对已完成的 timeline 前缀做直接检索，跳过大纲，答案标记“部分结果”；
2. 每完成 N 分钟增量生成一次部分大纲（额外 LLM 调用）；
3. 等全片完成再开放问答。

v1 选 3。schema 里保留 `generation + seq`，但发布仍然走当前的成功事务；等 Q&A 稳定后再做 1 或 2。不要为了一个演示效果，先破坏“只发布完整结果”的栅栏。

### 2.5 补帧必须确定、可预算，不能自由 ReAct

“答案缺视觉细节才回看帧”是对的，但不能把决定权完全交给模型。否则模型会习惯性地说“我需要看图”，每道题都触发图像输入，成本梯度失效。

v1 的硬约束：

- 每题最多 2 次模型调用：文本答案一次；只有触发补帧才第二次；
- 每题最多 2 张图；
- 触发条件 = 问题含视觉词（画面/颜色/图表/界面/动作/字幕/左边/右边…）**或**模型 JSON 明确返回 `needsFrames`；
- 并且命中的 timeline 行确实带 `FRAME` 来源；没有帧就跳过；
- 记录 `framesFetched / providerCalls`，eval 里把“补帧率”当成一等指标。

如果帧描述太泛，补帧率会很高。那时应该改描述 prompt 或抽帧策略，而不是把补帧开关一直打开。

### 2.6 报告先冻结，不要在同一次改动里删除

当前报告路径不只是“给人看的文字”。它包含：

- 逐窗 writer + Critic 的受控生成；
- 跨窗证据引用校验；
- 失败重试与检查点复用；
- 章节、证据、任务状态同事务发布；
- 大量回归测试。

在 Q&A 还没证明能替代它之前删掉，会把这些回归一起丢掉。v1 的做法：

- 新 timeline 任务 `timeline.report = null`，页面只显示大纲 + 时间轴 + 问答；
- legacy 解析路径、`parse_chapter_section`、`DeepSeekReports` 原样保留；
- 默认 pipeline 先保持 `legacy`，验收通过后再单独切换；
- 报告是否下线，等 eval 和产品决定，单独一次改动。

### 2.7 每帧一句描述，仍然应该 4 帧一批

“每帧一句”描述的是输出粒度，不是调用粒度。当前 OCR 已经每批 4 帧，一次请求返回 4 个 `frameId + text`。把输出扩成：

```json
{"frames": [
  {"frameId": "F0", "description": "一位讲师站在白板前，右侧有柱状图", "text": "Q3 收入 +56K"},
  ...
]}
```

调用次数与现在的 OCR 相同，但多了画面语义。2 小时视频按每 120 秒 12 帧的上限计算约 720 帧，即约 180 次视觉调用；如果一帧一次就是 720 次，成本差 4 倍。**批处理不破坏“每帧一句”，只是不浪费请求。**

### 2.8 没有 embedding 和向量库，面试叙事确实不完整

严格说，RAG 的检索器不强制是向量；关键词/全文检索也是 RAG。但面试里如果只讲一个检索通道，很容易被追问“embedding 呢、向量库呢、召回率怎么测”，故事确实不够完整。

所以这一版把两个通道都做成 **v1 主路径**：

- 每行 timeline 用 BGE-M3 生成 embedding，写入 Qdrant；
- 每章大纲也生成 embedding，用来做章节路由；
- 每行 timeline 同时进入 Lucene 内存索引，用真正的 BM25 做关键词召回；
- 在线同时跑 dense 和 BM25，用 RRF 融合；
- Qdrant 不可用时退回 Lucene BM25，BM25 索引重建失败时退回 Qdrant，不让问答整体挂掉。

这不是“为了用向量而用向量”：向量负责同义改写，BM25 负责数字、专名和短词，两者互补。面试时可以讲清楚“为什么不是纯向量”，比只贴一个向量库更有内容。

## 3. v1 目标形态

### 3.1 离线链路

```text
上传完成
  → 现有 ParseWorker / VideoParser（双路并行）
  → ASR：30 秒 chunk，保留真实起止时间
  → 抽帧：现有首帧 + scene 变点 + 每窗配额
  → [Phase 2] 4 帧/批 VLM：description + text
  → TimelineAssembler：目标 10 秒、源驱动合并
  → 同一事务发布：
       parse_timeline   （在线读模型）
       parse_evidence   （原始证据，沿用现有）
       parse_chapter    （大纲，无 sections）
  → 派生索引：
       Lucene BM25      （数字、专名、短词；内存倒排）
       BGE-M3 embedding → Qdrant（timeline + 大纲章节）
  → parse_index_job.status = READY
```

v1 **不生成报告、不跑 Critic、不新增帧描述调用**。`VideoParser.parse(..., ocr)` 已经接受一个 `Ocr` 回调，v1 直接传 `stills -> List.of()` 跳过 OCR；帧仍然会抽、会上传，作为 step 3 的候选素材。

抽帧模式：v1 复用现有 scene 变点（已经实现并有测试）；如果你坚持要固定间隔，只在 `MediaExtractor` 加一个 `fixed` 分支，不要新增抽帧组件。Phase 2 再考虑 scene + 最大间隔的混合。

> 可选：当前 OCR 已经实现且有测试，保留它并不增加开发量，只增加调用费。如果你希望 MVP 就能回答屏幕文字题，保留 OCR，把 `O` 证据合并进 timeline 的 `text`；Phase 2 再用“4 帧/批 description + text”替换它。不要在 MVP 里为了“不做 OCR”专门删除现有 OCR 代码。

### 3.2 timeline 行契约

```json
{
  "seq": 12,
  "startSeconds": 120.0,
  "endSeconds": 150.0,
  "text": "讲者介绍本季度收入增长，画面右侧出现柱状图。Q3 收入 +56K。",
  "src": [
    {"type": "ASR", "id": "T4"},
    {"type": "FRAME", "id": "F12", "frameIndex": 12},
    {"type": "OCR", "id": "O12", "frameIndex": 12}
  ]
}
```

规则：

| 规则 | 说明 |
| --- | --- |
| `seq` | 任务内从 0 递增，按 `startSeconds` 排序；不是全局 ID |
| `start/end` | 原视频绝对秒；半开区间 `[start, end)`；`end > start` |
| `text` | 合并后的可检索文字；允许为空（只有帧、尚未有描述时） |
| `src` | 至少 1 项；每项能解析到 `parse_evidence` 或 `frames[]` |
| 不重复 | 一段 ASR 只进入一行，不因为跨 10 秒边界而复制 |
| 原始优先 | 行文字可截断/合并，`parse_evidence` 保留原文；引用以原始证据为准 |
| 可重建 | 给定同一份 `parse_evidence` + 帧描述，`TimelineAssembler` 应可重跑得到相同结果 |
| 允许空洞 | timeline 不要求覆盖全片；没有语音/帧的空档可以没有行。大纲必须从 0 覆盖到 duration |
| 帧行跨度 | 纯帧行没有自然结束时间时，按目标窗口扩到 `min(start + W, duration)`；这是检索窗口，不是“事件精确结束” |

一个 30 秒 ASR + 3 帧的例子：

```text
ASR T0: 0–30 秒
帧 F0: 3 秒，F1: 12 秒，F2: 21 秒
→ timeline[0] = [0, 30)，text = ASR 文本 + 三帧描述，src = [T0, F0, F1, F2]
```

不要切成 `[0,10)`、`[10,20)`、`[20,30)` 三行再各放一份 ASR 文本。那样 top-k 会反复命中同一段话，邻居扩展也会重复。

### 3.3 数据库迁移

新增 `V5__timeline_outline.sql`。不要修改 V1–V4，不要删除旧列。

```sql
ALTER TABLE parse_task
    ADD COLUMN pipeline VARCHAR(16) NOT NULL DEFAULT 'legacy' AFTER parse_version;

ALTER TABLE parse_chapter
    ADD COLUMN keywords JSON NULL AFTER summary;

CREATE TABLE parse_timeline (
    task_id BIGINT NOT NULL,
    generation BIGINT NOT NULL,
    seq INT UNSIGNED NOT NULL,
    start_seconds DOUBLE NOT NULL,
    end_seconds DOUBLE NOT NULL,
    text MEDIUMTEXT NOT NULL,
    src JSON NOT NULL,
    PRIMARY KEY (task_id, generation, seq),
    KEY idx_timeline_time (task_id, generation, start_seconds),
    CONSTRAINT chk_timeline_span CHECK (end_seconds > start_seconds),
    CONSTRAINT chk_timeline_src CHECK (JSON_LENGTH(src) > 0),
    CONSTRAINT fk_timeline_task FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

说明：

- 不在 MySQL 建 FULLTEXT。关键词检索由独立的 Lucene 内存索引负责，MySQL 只存正文、时间和来源。
- `generation` 为 Phase 3 的增量可见预留；v1 只在成功事务里写当前 generation。
- V5 同时建立 `parse_index_job`，以任务、generation 和独立的索引版本标识一次派生结果。记录 PENDING / BUILDING / READY / FAILED、领取代次、租约和脱敏的错误。API 用 MISSING 表示当前配置尚未建立索引；旧报告任务无需索引作业。
- 不建 `parse_outline`。`parse_chapter` 已经有 `chapter_index/start/end/title/summary`，加 `keywords` 后正好是大纲；旧任务的 sections 继续可读。
- `parse_chapter_section` 对 timeline 任务为空；[ChapterStore](../server/src/main/java/com/videotrace/parse/ChapterStore.java) 的 `LEFT JOIN` 已经能返回空 sections。
- 若目标 MySQL 低于 8.0.16，`CHECK` 不生效；可以删掉两条 CHECK，由 Java 校验兜底。

### 3.4 大纲：两段式，不跑 Critic

复用 `parse_chapter` 作为大纲表。`VideoChapter` 增加 `keywords` 字段，保留旧的 6 参数构造器，避免改所有测试。

```text
timeline 行
  → BatchPlanner：每批目标 5 分钟；硬上限 40 行 / 6000 字符
  → Map：每批一次 LLM，返回 summary + keywords
  → Reduce：一次 LLM，把连续批次合并成 N 章
  → 校验：连续覆盖、无重叠、无空洞、最后一章到片尾
  → 写 parse_chapter（sections = []）
```

**批次**

- 按 timeline 顺序切，保留 `[#seq mm:ss]` 时间戳；
- 每批目标 5 分钟；超过 5 分钟、40 行或 6000 字符就切批；2 小时约 24 批；
- 空 text 的行跳过，但仍参与批次边界；第一批 `start=0`，最后一批 `end=duration`；
- 每批必须有明确 `batchId`、`start`、`end`；
- 整条 timeline 都没有可用文字时，直接生成一章 `[0,duration)` 的“全片”占位大纲，不调用 Reduce。

**Map prompt 要点**

```text
你是视频时间轴摘要器。输入是同一视频连续时间段的带时间戳文本。
用中文概括这段讲了什么，列出 3-6 个可用于检索的主题词/实体。
不要引入输入没有的事实，不要输出时间。
返回 JSON：{"summary":"...","keywords":["..."]}
```

**Reduce prompt 要点**

```text
你是视频大纲编辑。输入是连续批次的摘要，每批有 batchId/start/end。
把连续批次合并成 target 章，必须从第 0 批到最后一章连续覆盖，不重叠、不留空。
只能使用输入中的 batchId 范围，不要编造时间。
返回 JSON：{"chapters":[
  {"firstBatch":0,"lastBatch":2,"title":"...","summary":"...","keywords":["..."]}
]}
```

**章节数目标**

```text
duration < 600s      → 1 章
否则                  → min(clamp(round(duration / 600), 3, 15), batchCount)
```

2 小时约 24 批，合并成约 12 章，每章约 10 分钟；step 1 选 1~2 章后约 10~20 分钟，比全片少一个数量级。不要为了凑“5 分钟”把大纲切碎；如果 eval 证明需要更细，再把章节目标改成 5 分钟、批次目标改成 2~3 分钟，并重新评估章节语义完整性。

**校验与兜底**

- `firstBatch=0`、`lastBatch=last`、相邻章 `firstBatch = 上一章 lastBatch + 1`；
- 章节时间由 batch 边界映射，不采用模型给出的秒数；
- 标题 ≤ 80 字，summary ≤ 600 字，keywords 3~6 个；
- JSON 无效或覆盖不连续：重试一次；仍失败则按固定批次数均分，标题用该批第一个关键词，标记为 fallback；
- Map 单批失败：重试一次；仍失败则用该批前 200 字作为 summary，keywords 为空；
- 不要因为大纲失败而丢掉整条 timeline；大纲可以标记 fallback 后继续提供问答。

首次解析时，大纲生成器读取装配完成的内存行，模型调用结束后统一发布。已发布的时间轴可以作为相同的输入重建大纲。

大纲调用走现有 [DeepSeekCalls](../server/src/main/java/com/videotrace/parse/DeepSeekCalls.java) 的检查点机制（任务此时是 `RUNNING`），步骤键：

```text
outline-b-{batchId}
outline-r-{level}
```

重投时已完成的批次直接复用，不重复计费。

### 3.5 索引：Qdrant 向量 + Lucene BM25，混合召回

v1 建三种索引，各干一件事：

| 索引 | 存什么 | 解决什么 |
| --- | --- | --- |
| Qdrant `dense` | timeline 行、大纲章节的 embedding | 同义改写、语义召回 |
| Lucene `BM25` | `parse_timeline.text` 的内存倒排 | 数字、专名、短词、精确匹配 |
| MySQL B-tree | `task_id/generation/start_seconds` | 时间过滤、邻居扩展 |

**不再使用 MySQL FULLTEXT。** MySQL FULLTEXT 不是 Okapi BM25，中文也只是 ngram 近似；既然面试要讲真 BM25，就用 Lucene 的 `BM25Similarity`。Lucene 是嵌入式 Java 库，不需要 ES/Solr 服务。

#### 3.5.1 Embedding 模型

默认用 **BGE-M3**：

- 中文/多语言，1024 维，适合视频里的中文口语和屏幕文字；
- 本地通过 Ollama 跑 `bge-m3`，或走任意 OpenAI-compatible `/v1/embeddings` 云端服务；
- **不要假设 DeepSeek 聊天接口同时提供 embedding**；单独配 `VT_EMBEDDING_BASE_URL`、`VT_EMBEDDING_MODEL`、`VT_EMBEDDING_DIM`。

配置示例：

```properties
videotrace.embedding.base-url=${VT_EMBEDDING_BASE_URL:http://127.0.0.1:11434/v1}
videotrace.embedding.api-key=${VT_EMBEDDING_API_KEY:}
videotrace.embedding.model=${VT_EMBEDDING_MODEL:bge-m3}
videotrace.embedding.revision=${VT_EMBEDDING_REVISION:}
videotrace.embedding.dimension=${VT_EMBEDDING_DIM:1024}
videotrace.embedding.batch-size=${VT_EMBEDDING_BATCH_SIZE:32}
```

Embedding 输入：

- timeline 行：`text`（ASR + 画面描述 + OCR），截断到 800~1000 字；
- 章节：`title + summary + keywords`；
- 不把 `seq`、时间戳拼进文本；时间放 payload，避免污染语义；
- 不直接 embedding 图片。Phase 2 先用 VLM 把帧变成文字再 embed；CLIP 图像向量是可选升级，不是 v1。

#### 3.5.2 Qdrant collection

一个 collection 同时存 timeline 和章节，靠 `kind` 区分：

```json
PUT /collections/{versioned_collection}
{
  "vectors": {"size": 1024, "distance": "Cosine"}
}
```

Point：

```json
{
  "id": "<由任务、generation、类型和行号派生的稳定 UUID>",
  "vector": [0.013, -0.021, "..."],
  "payload": {
    "task_id": 42,
    "generation": 7,
    "index_version": "<索引版本>",
    "kind": "timeline",
    "seq": 281,
    "chapter_index": 3,
    "start_seconds": 2820.0,
    "end_seconds": 2850.0,
    "text_hash": "sha256(text)",
    "embedding_model": "bge-m3"
  }
}
```

要点：

- point ID 由 `taskId + generation + kind + seq` 决定，重复 upsert 不会产生重复点；
- `text_hash + embedding_model` 用于判断是否可以跳过重算；
- payload 建索引：`task_id`（integer）、`generation`（integer）、`kind`（keyword）、`chapter_index`（integer）；
- MySQL 是事实源，Qdrant 只存向量和元数据；检索命中后按 `seq` 回 MySQL 取 `text/src/start/end`，避免两份文本不一致；
- 重新解析产生新 generation，Qdrant 按 `task_id + generation` 过滤；旧点清理是后台任务，不阻塞新结果。

#### 3.5.3 Lucene BM25 内存索引

不引入 ES，直接用 Lucene：

- `ByteBuffersDirectory`：纯内存索引，不落盘；
- `CJKAnalyzer`：中文按二元组切；要词级切分可换 `SmartChineseAnalyzer`；
- `BM25Similarity(1.2f, 0.75f)`：真正的 BM25；
- `IndexSearcher`：线程安全，线上默认取 top 12。

Maven 依赖：

```xml
<dependency>
  <groupId>org.apache.lucene</groupId>
  <artifactId>lucene-core</artifactId>
  <version>9.11.1</version>
</dependency>
<dependency>
  <groupId>org.apache.lucene</groupId>
  <artifactId>lucene-analysis-common</artifactId>
  <version>9.11.1</version>
</dependency>
<dependency>
  <groupId>org.apache.lucene</groupId>
  <artifactId>lucene-queryparser</artifactId>
  <version>9.11.1</version>
</dependency>
```

最小骨架：

```java
public final class LuceneBm25Index implements AutoCloseable {
    private final Directory directory;
    private final Analyzer analyzer;
    private final DirectoryReader reader;
    private final IndexSearcher searcher;

    public LuceneBm25Index(List<Row> rows) throws IOException {
        this.directory = new ByteBuffersDirectory();
        this.analyzer = new CJKAnalyzer();

        var config = new IndexWriterConfig(analyzer)
                .setOpenMode(IndexWriterConfig.OpenMode.CREATE)
                .setSimilarity(new BM25Similarity(1.2f, 0.75f));

        try (var writer = new IndexWriter(directory, config)) {
            for (Row row : rows) {
                var doc = new Document();
                doc.add(new StoredField("seq", row.seq()));
                doc.add(new IntPoint("chapter_index", row.chapterIndex()));
                doc.add(new StoredField("chapter_index", row.chapterIndex()));
                doc.add(new TextField("text", row.text(), Field.Store.NO));
                writer.addDocument(doc);
            }
        }

        this.reader = DirectoryReader.open(directory);
        this.searcher = new IndexSearcher(reader);
        this.searcher.setSimilarity(new BM25Similarity(1.2f, 0.75f));
    }

    public List<Hit> search(String question, List<Integer> chapters, int topK) throws Exception {
        var parser = new QueryParser("text", analyzer);
        var text = parser.parse(QueryParser.escape(question));

        var chapterFilter = new BooleanQuery.Builder();
        for (int chapter : chapters) {
            chapterFilter.add(IntPoint.newExactQuery("chapter_index", chapter), BooleanClause.Occur.SHOULD);
        }

        var query = new BooleanQuery.Builder()
                .add(text, BooleanClause.Occur.MUST)
                .add(chapterFilter.build(), BooleanClause.Occur.FILTER)
                .build();

        TopDocs top = searcher.search(query, topK);
        var stored = reader.storedFields();
        var result = new ArrayList<Hit>();
        for (ScoreDoc sd : top.scoreDocs) {
            int seq = stored.document(sd.doc).getField("seq").numericValue().intValue();
            result.add(new Hit(seq, sd.score));
        }
        return result;
    }

    @Override
    public void close() throws IOException {
        reader.close();
        directory.close();
        analyzer.close();
    }

    public record Row(int seq, int chapterIndex, String text) {}
    public record Hit(int seq, float score) {}
}
```

说明：

- `seq` 存 `StoredField`，查询命中后能回到 MySQL 取原文；
- `chapter_index` 用 `IntPoint` 建倒排过滤，避免跨章节召回；
- `CJKAnalyzer` 对单字查询不友好；如果 eval 发现单字/数字召回差，换 `SmartChineseAnalyzer` 或加 `StringField` 精确字段；
- 索引构建时间、冷启动和查询延迟按 §7.2 实测；
- 索引不可变，查询线程安全；重新解析时按 `taskId:generation` 重建，旧索引 `close()`；
- 进程重启后从 MySQL 重建，不持久化；这是内存索引，不是数据库。

#### 3.5.4 索引构建与状态

MySQL 保存原始证据、时间轴和大纲，索引可独立重建。

- 在发布事务内写入时间轴、大纲及该索引版本的 PENDING 作业。进程在提交后立即退出，重启时仍能发现待办。
- 后台领取 PENDING 或租约过期的 BUILDING 作业，按任务、generation、索引版本及领取代次校验完成状态。旧执行无法覆盖新执行的 READY。
- 从已发布的行和章节构建 Lucene 内存索引，批量计算 embedding 并写入对应版本的 Qdrant collection。同一内容与向量模型版本可复用；查询结果按任务及 generation 回 MySQL 取原文。
- 重启后 Lucene 可从 MySQL 按需恢复。dense 尚未可用时普通问答可走 BM25，显式时间直查仍可用。手动 `POST /reindex` 为当前索引版本重新排队，解析状态保持 SUCCEEDED。

#### 3.5.5 混合召回与 RRF 融合

一次查询只算一次 query embedding，然后：

1. 全片总结与跨章综合直接在全片召回。普通问题先选章，Qdrant 搜 `kind=chapter`，过滤 `task_id/generation`，top 3；再和关键词分数融合，取 top 2 章；
2. **行召回**：
   - Qdrant 搜 `kind=timeline`，过滤 `task_id/generation`，选章时追加章号条件，top 12；
   - Lucene BM25 在同样的章节范围内搜 top 12；
   - 用 RRF 融合两路排名，取 top 8；
3. **邻居扩展**：对 top 8 取 `seq-1/seq+1`，去重、按时间排序，最终最多 12 条；
4. 如果 Qdrant 不可用，只走 Lucene BM25；如果 Lucene 索引重建失败，只走 Qdrant；两路都为空，取章节内按时间的前 6 条。

RRF 公式：

```text
score(seq) = Σ 1 / (60 + rank_i(seq))
```

RRF 的好处是不用归一化“向量相似度”和“BM25 分数”，两路排名直接融合。60 是常用常数，先不调。

**术语要分清：RRF 是“融合排序”，不是 Cross-Encoder 重排。** v1 不做 `bge-reranker`；如果以后加，才是 RRF 之后的精排阶段。

#### 3.5.6 为什么是 Qdrant + Lucene，不是 ES / Milvus

| 方案 | 优点 | 问题 | 结论 |
| --- | --- | --- | --- |
| **Qdrant + Lucene** | 向量库 + 嵌入式 BM25；无 ES 集群；Lucene 是 ES 的发动机 | 两个索引要各自维护 | **v1 默认** |
| Elasticsearch 一栈 | BM25 + kNN + RRF 一个引擎 | 多一个集群；要懂 analyzer/mapping/分片 | 不选 |
| Milvus 2.5 | BM25 + dense hybrid 一个库 | 单机部署重 | 团队已有再用 |
| MySQL FULLTEXT | 零新增依赖 | 不是 BM25，中文 ngram 弱 | 不选 |

单条 2 小时视频约 720 行，Qdrant 和 Lucene 都是明显 overkill 的量级；但它们的价值是让“向量检索”和“BM25”都成为真实链路，并且能在面试里讲清楚索引、过滤、融合和降级。不要为了显得高级上 ES 集群。

#### 3.5.7 面试官追问 BM25 / Lucene 怎么答

> 我用 Lucene 的 `BM25Similarity`，索引放 `ByteBuffersDirectory`，纯内存，按任务、generation 和索引版本缓存；中文用 `CJKAnalyzer` 做二元切分。查询取 top 12，再和 Qdrant 的 dense top 12 做 RRF。没有上 ES，因为单条视频只有几百行，Lucene 作为嵌入式库足够，不需要多一个集群。

如果追问“为什么不用 ES”：Lucene 就是 ES 的底层引擎；当前单机、单用户、几百个 chunk，ES 的分布式、分片、运维能力用不上。如果数据量到百万级或多实例，再换 ES/Solr。

如果追问“RRF 和 rerank 的区别”：RRF 只看两路排名，是融合；Cross-Encoder 看 query-passage 交互，是精排。v1 没有精排，RRF 后直接交给模型。

### 3.6 开关与版本

新增配置：

```properties
videotrace.parse.pipeline=${VT_PARSE_PIPELINE:legacy}
videotrace.parse.timeline-window-seconds=${VT_TIMELINE_WINDOW_SECONDS:10}
videotrace.parse.outline-batch-seconds=${VT_OUTLINE_BATCH_SECONDS:300}
videotrace.parse.outline-batch-chars=${VT_OUTLINE_BATCH_CHARS:6000}
videotrace.qa.top-chapters=${VT_QA_TOP_CHAPTERS:2}
videotrace.qa.top-lines=${VT_QA_TOP_LINES:12}
videotrace.qa.max-frames=${VT_QA_MAX_FRAMES:2}
videotrace.qa.capacity=${VT_QA_CAPACITY:4}
videotrace.qa.rate=${VT_QA_RATE:1}
videotrace.qa.debug=${VT_QA_DEBUG:false}
videotrace.embedding.base-url=${VT_EMBEDDING_BASE_URL:http://127.0.0.1:11434/v1}
videotrace.embedding.api-key=${VT_EMBEDDING_API_KEY:}
videotrace.embedding.model=${VT_EMBEDDING_MODEL:bge-m3}
videotrace.embedding.revision=${VT_EMBEDDING_REVISION:}
videotrace.embedding.dimension=${VT_EMBEDDING_DIM:1024}
videotrace.embedding.batch-size=${VT_EMBEDDING_BATCH_SIZE:32}
videotrace.qdrant.url=${VT_QDRANT_URL:http://127.0.0.1:16333}
videotrace.qdrant.collection=${VT_QDRANT_COLLECTION:videotrace_chunks}
videotrace.qdrant.api-key=${VT_QDRANT_API_KEY:}
videotrace.bm25.k1=${VT_BM25_K1:1.2}
videotrace.bm25.b=${VT_BM25_B:0.75}
videotrace.bm25.analyzer=${VT_BM25_ANALYZER:cjk}
```

解析与检索分别使用独立版本。

- `legacy` 继续使用现有 `ds-...` 版本；
- timeline 的解析版本包含抽帧、ASR、装配和大纲生成规则。索引版本单独标识 embedding 服务/模型修订、维度、collection、文本预处理及 BM25 配置。调整检索配置只从已发布时间轴和大纲重建索引，保留原 taskId 和 ASR 检查点。不同向量空间使用版本化 collection，查询缓存也按编码配置隔离。
- [ParseQueue](../server/src/main/java/com/videotrace/parse/ParseQueue.java) 的 topic/group 已经按版本隔离，新旧任务不会互相消费；
- `parse_task.pipeline` 记录提交时的选择；旧行默认 `legacy`；
- 同一媒体从 legacy 切到 timeline 会因版本不同创建新任务；旧任务仍按原 `taskId` 可读，不要原地覆盖；
- **默认值先保持 `legacy`**，等第 7 节验收通过后，再单独改默认值并更新 README；
- `timeline` 分支需要 DeepSeek 生成大纲，`VT_PARSE_PROVIDER=mock` 仍走 legacy；启动时若 `timeline + mock`，直接报配置错误或明确回落 legacy，不要静默跑一半。测试里用回环 HTTP 替身模拟 DeepSeek，不要为 mock 另写一套大纲逻辑。

### 3.7 失败恢复

timeline 任务也会失败：ASR 重试耗尽、大纲 JSON 连续无效、发布事务异常。现有的 `resumeOcr` 只认旧版单帧 OCR 错误，不能直接复用。

要求：

- `POST /api/parse-tasks/{taskId}/resume` 对 `FAILED` 且 `pipeline=timeline` 的任务重新置 `QUEUED` 并写 outbox；
- 沿用同一个 `taskId`，保留 `parse_provider_call` 里已成功的 ASR / outline 步骤；
- 不要因为失败新建第二个任务，也不要重复调用已缓存的步骤；
- 旧版 OCR 恢复逻辑保持原样，不要为了 timeline 改坏它；
- 任务查询返回的 `retryable` 对 timeline `FAILED` 置 true，页面才显示“继续解析”；
- 验收：模拟“ASR 成功、大纲失败”，恢复后 ASR 调用数为 0，只重跑未完成的大纲步骤。

索引失败是另一类：

- 解析任务已经是 `SUCCEEDED`，但 `index_status=FAILED`；不要把它改成 `FAILED`，否则会丢掉已发布的 timeline/大纲；
- `POST /api/parse-tasks/{taskId}/reindex` 重新跑 `IndexService.build`，复用 `text_hash + model` 跳过未变化的点；
- 页面显示“索引构建中/失败，当前使用 Lucene BM25，可重试”；重试调用 `POST /reindex`；
- Qdrant 长时间不可用时，问答可以临时降级为纯 Lucene BM25，trace 标记 `dense=false`。

## 4. 在线三步

### 4.1 Step 1：定位

根据问题与已发布大纲确定检索范围。普通问题最多选两章，整片概括或跨章综合使用全片范围。

顺序：

1. **显式时间直查**。例如 `第 47 分钟` 和 `47:00` 指向 2820 秒。按原始半开区间直取覆盖行，空洞或越界返回材料不足。此分支跳过章节路由、查询 embedding 和关键词搜索。
2. 识别整片概括、跨章或前后呼应、多个案例的综合比较。如果比较的主题明确命中多个大纲标题或关键词且没有一章包含全部命中词，也走全片。限定单章的概括、普通事实问题沿用选章。两条路径都只需计算一次查询向量，全片路径跳过章节排名，直接进入行召回。
3. **章节向量路由**：Qdrant 搜 `kind=chapter`，过滤 `task_id/generation`，取 top 3。查询只带问题，不带时间。
4. **确定性评分**（Java，10~20 章，开销可忽略）：
   - 标题精确等于问题：+5；
   - 问题包含标题 / 标题包含问题：+3；
   - keyword 精确命中：每个 +2，最多 +4；
   - 标题 + 摘要的字符二元组重合率 × 2；
   - 摘要包含问题：+1。
5. **融合**：对章节向量排名和确定性分数做 RRF/加权，取 top 2；最高分低于阈值视为未命中。
6. **未命中 fallback**：跳过章节裁剪，直接在整条 timeline 上做 step 2；trace 标记 `outlineMiss=true`。不要调用 LLM 选章。

Qdrant 不可用时，第 3 步跳过，只用确定性评分；不要因为向量库挂了就让问答不可用。

注意：step 1 的候选是“章”，不是“行”。章边界由大纲决定，不要求和 10 秒窗口对齐。

### 4.2 Step 2：检索

在选定范围内同时运行两路召回，再用 RRF 融合。主动全片的 trace 标记为 `GLOBAL_SUMMARY` 或 `CROSS_CHAPTER`，选中章节为 `CHAPTERS`，选章未命中回全片为 `GLOBAL_FALLBACK`。

```text
dense:   Qdrant kind=timeline，filter task/generation/chapter_index in topChapters，top 12
bm25:    Lucene BM25，章节范围 [chapter.start-5, chapter.end+5]，top 12
fusion:  RRF(dense, bm25) → 取前 8
expand:  每条取 seq-1 / seq+1 邻居 → 去重 → 按时间排序
budget:  最多 12 条，总字符 <= 5000
```

规则：

- 两路各自保留自己的排名，不要先把向量相似度和 BM25 分数硬加权；RRF 不需要归一化；
- 数字、专名、短词以 BM25 为主；同义改写、口语表达以向量为主；
- 邻居扩展允许跨章边界 1 行，因为答案经常从边界开始；
- 先保留融合排名靠前的核心命中，再用剩余名额补邻居，最后按时间展示。每条 prompt 文本截断到 400 字，保留 `seq` 和 `[start,end]`；
- 空 text 的行不进入文本 prompt，但可以保留在候选里供 step 3 取帧；
- dense 为空：只用 BM25；BM25 为空：只用 dense；两路都为空：取章节内按时间的前 6 条；
- 整条 timeline 无命中：返回“未找到相关片段”，不要编造；
- 查询长度上限 500 字；空问题返回 400。

Qdrant 使用统一的 Query Points REST API，向量置于 `query` 字段，结果从 `result.points` 读取。离线验收固定容器版本，对真实服务断言目标行的 ID、任务和 generation。[接口定义](https://api.qdrant.tech/api-reference/search/query-points)

```json
POST /collections/{versioned_collection}/points/query
{
  "query": [0.013, -0.021, "..."],
  "filter": {
    "must": [
      {"key": "task_id", "match": {"value": 42}},
      {"key": "generation", "match": {"value": 7}},
      {"key": "kind", "match": {"value": "timeline"}},
      {"key": "chapter_index", "match": {"any": [3, 4]}}
    ]
  },
  "limit": 12,
  "with_payload": true
}
```

Qdrant 不可用时，只走 Lucene BM25；trace 标记 `dense=false`。

step 2 不调用 LLM；query embedding 在 step 1 已经算过，直接复用。

### 4.3 Step 3：补帧

v1 就实现这条链路：帧已经存在，不需要等 VLM 描述。差别只是 v1 没有画面描述，纯视觉问题只能靠 ASR/OCR 先命中相关片段；Phase 2 补上描述后再降低补帧率。

第一轮只发文本材料，要求模型返回：

```json
{"answer": "...", "citations": [12, 15], "needsFrames": [12]}
```

是否补帧：

```text
visualIntent = 问题命中视觉词表
candidateFrames = citations 中带 FRAME 来源的行
if (!visualIntent && needsFrames 为空) → 结束
if (candidateFrames 为空) → 结束，答案里说明“没有可回看的画面”
取 candidateFrames 前 2 张 → 读取 JPEG → 第二次模型调用
```

第二次调用把图片作为 `Media` 传入，prompt 增加：

```text
以下是相关画面：图1 对应 #12，图2 对应 #15。
结合画面修正答案；仍然只能引用已有编号；没有依据就保持不确定。
```

约束：

- 每题最多 2 次 provider 调用、2 张图；
- **2 次是总预算**：第一轮 JSON 无效时可以重试一次，但这次重试就占掉补帧名额，不能再进行第二轮；不要出现“文本重试 + 补帧”共 3 次；
- 图片从 MinIO 读，单张 ≤ 512 KiB，尺寸沿用现有 640×360；
- 第二次调用失败时返回第一轮答案，并标注“画面读取失败”；
- trace 记录 `framesFetched`、`providerCalls`。

### 4.4 答案格式与引用校验

System prompt：

```text
你是视频问答助手。只使用给定的大纲和时间轴片段回答。
每条事实后用 [#序号] 标注引用，序号只能来自材料；不要编造时间、数字、画面内容。
材料不足时直接说“现有材料不足以回答”，并说明缺什么。
返回 JSON：{"answer":"...","citations":[12,15],"needsFrames":[12]}。
```

校验：

- `citations` 必须是输入行 `seq` 的子集；非法编号丢弃并记 warning；
- `needsFrames` 必须是 `citations` 中带 `FRAME` 来源的子集；否则忽略；
- `answer` 为空或超长（> 2000 字）拒绝，要求重试一次；
- API 返回的引用时间来自 `parse_timeline`，不采用模型输出；
- 没有引用但答案包含具体事实：允许返回，但 trace 标记 `uncited=true`，eval 里算不通过。

### 4.5 API

```http
POST /api/parse-tasks/{taskId}/ask
Content-Type: application/json

{"question": "第 47 分钟讲了什么？"}
```

成功响应：

```json
{
  "answer": "第 47 分钟主要讲了……[#281]",
  "citations": [
    {
      "seq": 281,
      "startSeconds": 2820.0,
      "endSeconds": 2850.0,
      "frameUrl": "/api/parse-tasks/42/frames/17"
    }
  ],
  "trace": {
    "chapters": [],
    "lines": [281],
    "outlineMiss": false,
    "explicitTime": 2820.0,
    "dense": false,
    "bm25": false,
    "embeddingMs": 0,
    "framesFetched": 0,
    "providerCalls": 1,
    "elapsedMs": 1234
  }
}
```

`trace` 仅在 `videotrace.qa.debug=true` 时返回。

错误：

| 状态 | 条件 |
| --- | --- |
| 400 | 问题为空或超过 500 字 |
| 404 | 任务不存在 |
| 409 | 任务未成功、pipeline 不是 timeline，或没有大纲 |
| 429 | QA 令牌桶等待超过 3 秒 |
| 502 | 模型返回无效/超时 |
| 503 | 未配置 DeepSeek；embedding/Qdrant 不可用时降级 Lucene BM25，不返回 503 |

### 4.6 在线调用路径：不要复用 `DeepSeekCalls`

[TaskStore.reserveCall](../server/src/main/java/com/videotrace/parse/TaskStore.java) 和 `completeCall` 都要求任务处于 `RUNNING`，并且会修改 `parse_task.attempts`。它适合解析阶段的可恢复步骤，不适合任务成功后的问答。

做法：

- 在 [ReportChat](../server/src/main/java/com/videotrace/parse/ReportChat.java) 增加一个 `askOnce(system, text, images)`：只发一次请求，不经过 `DeepSeekCalls`，返回模型文本；
- `ask(...)` 保持原样，内部改为 `calls.execute(..., () -> new Reply(200, askOnce(...), ""))`，legacy 行为不变；
- 新增 `QaService` 直接调用 `askOnce`，自己做最多 2 次尝试（仅 5xx / 网络错误重试）；
- 新增 `EmbeddingClient`：调用 OpenAI-compatible `/v1/embeddings`，批量 32/64，失败重试 2 次；不要走 `DeepSeekCalls`；
- 新增 `QdrantIndex`：upsert/search/delete，超时 3 秒；查询失败降级 Lucene BM25，不抛给用户；
- [ParseLimits](../server/src/main/java/com/videotrace/parse/ParseLimits.java) 增加两个独立令牌桶：`qa`（模型，容量 4、1/s）和 `embedding`（容量 8、2/s）；每次实际外呼取一个令牌；
- 查询向量缓存键包含编码服务/模型修订、维度和问题摘要，过期时间为 1 小时。
- 等待超过 3 秒返回 429，不让 HTTP 线程长时间阻塞；
- 不复用 `parse_provider_call` 记账；v1 只打日志和 trace。

在线链路：

```text
question
  → 显式时刻取覆盖行；普通问题计算一次 query embedding（可缓存）
  → 全片总结、跨章综合使用全片；普通问题按章节向量和词面信号选至多两章，未命中回全片
  → Qdrant timeline search + Lucene BM25（各 top 12）
  → RRF → top 8 → 邻居扩展 → 12 行
  → LLM 作答（1~2 次）
```

### 4.7 页面

- [ParseTimeline.jsx](../client/src/ParseTimeline.jsx) 按 `timeline.chapterCount` 显示章节。timeline 任务的 `report` 为空时，页面独立显示视频大纲。
- 问答面板提供提问、回答和引用列表。点击时间跳到证据，有帧链接时可打开原图。[AskPanel.jsx](../client/src/AskPanel.jsx)
- `AskPanel` 读取 `task.indexStatus`：`PENDING` 显示“索引构建中，当前降级为 Lucene BM25”，`FAILED` 显示“索引失败，可重试”，`READY` 正常；建索引中的 BUILDING 同样允许提问，重试调用 `POST /reindex`。
- [parseTask.js](../client/src/parseTask.js) 增加 `askTask(taskId, question, signal)` 和 `reindexTask(taskId, signal)`。
- 旧任务（`pipeline=legacy`）不显示 AskPanel，报告页面保持原样。
- 前端测试至少覆盖：提问成功渲染答案/引用、409/429/网络错误提示、索引未就绪时仍可提问、`report=null` 时大纲仍显示。

### 4.8 v1 明确不做

- 不做“纯向量、不要 BM25”的单路方案；v1 必须是 dense + BM25 混合；
- 不做 CLIP 图像向量（Phase 2 先把帧变成文字再 embed）；
- 不做 reranker（先看 RRF 的召回够不够，不够再加）；
- 不做多轮对话、指代消解、查询改写；
- 不做流式输出；
- 不做模型自主 ReAct / 多工具循环；
- 不做图片以外的视觉工具（裁剪、放大、逐帧播放）；
- 不做“边解析边问”的 UI；
- v1 不承诺纯视觉题：没有 ASR/OCR 文字线索的片段，step 2 可能检不到；这类题由 Phase 2 的帧描述解决。

## 5. 代码接入点

| 位置 | 改什么 | 注意事项 |
| --- | --- | --- |
| [V5 migration](../server/src/main/resources/db/migration/) | `parse_timeline`、`parse_chapter.keywords`、`parse_task.pipeline`、`parse_index_job` | 只加不删；旧行默认 legacy |
| [compose.yaml](../compose.yaml) | 增加 Qdrant；本地 embedding 再加 Ollama | 两个服务都可延迟启动；Qdrant 不可用时 BM25 兜底 |
| [DeepSeekSettings](../server/src/main/java/com/videotrace/parse/DeepSeekSettings.java) | pipeline 开关、`tl-v1-…` 解析版本 | 旧 `ds-` 版本不变 |
| [ParseWorker](../server/src/main/java/com/videotrace/parse/ParseWorker.java) | `publishTimeline` 分支；提交后触发 `IndexService` | legacy 路径原样保留 |
| [VideoParser](../server/src/main/java/com/videotrace/parse/VideoParser.java) | v1 传 no-op OCR；Phase 2 增加 vision 回调 | 不改现有默认行为 |
| 新增 `TimelineAssembler` | 把 `VideoContext` + 帧描述合成 timeline 行 | 纯函数，单测覆盖边界 |
| 新增 `TimelineStore` | 批量插入、按时间读、按 seq 取行 | 不直接暴露 JDBC 给 controller；BM25 由 `LuceneBm25Index` 建 |
| 新增 `OutlineGenerator` | 两段式摘要/合并、校验、fallback | 走 `ReportChat.ask` + `DeepSeekCalls` 检查点 |
| 新增 `EmbeddingClient` | OpenAI-compatible `/v1/embeddings`，批量/重试/维度校验 | 不假设 DeepSeek 提供 embedding |
| 新增 `QdrantIndex` | collection 初始化、upsert、search、delete、payload filter | 只存向量和元数据，正文回 MySQL |
| 新增 `LuceneBm25Index` | `ByteBuffersDirectory` + `BM25Similarity` + `CJKAnalyzer` | 纯内存，按 `taskId:generation` 缓存，旧索引 `close()` |
| 新增 `Bm25IndexCache` | 懒加载/预热、按 generation 失效 | 进程重启从 MySQL 重建 |
| 新增 `IndexService` | 章节映射、批量 embed、Qdrant upsert、Lucene 构建、`index_status` | Qdrant 失败不改解析状态；Lucene 失败只记日志 |
| [TaskStore](../server/src/main/java/com/videotrace/parse/TaskStore.java) | `submit` 写 pipeline；`succeedWithTimeline`；`index_status` | 和 `succeedWithChapters` 共用事务栅栏 |
| [ChapterStore](../server/src/main/java/com/videotrace/parse/ChapterStore.java) | 保存/读取 keywords；大纲查询 | sections 可为空 |
| [ParseController](../server/src/main/java/com/videotrace/parse/ParseController.java) | `TaskView.pipeline/indexStatus`；`POST /ask`；`POST /reindex` | 旧接口字段不破坏 |
| [ReportChat](../server/src/main/java/com/videotrace/parse/ReportChat.java) | 抽 `askOnce` | 不改变 `ask` 的重试语义 |
| 新增 `RetrievalService` | step 1/2、query embedding、dense+BM25 RRF、邻居扩展 | 不调用 LLM；Qdrant 失败降级 BM25 |
| 新增 `QaService` | step 3、prompt、JSON 校验、引用 | 最多 2 次模型调用 |
| [ParseLimits](../server/src/main/java/com/videotrace/parse/ParseLimits.java) | `qa` 和 `embedding` 两个令牌桶 | 与解析桶隔离 |
| [pom.xml](../server/pom.xml) | 增加 Lucene core/analysis-common/queryparser | 版本用 9.x，不引入 ES 客户端 |
| [application.properties](../server/src/main/resources/application.properties) | embedding/Qdrant/BM25/QA 配置 | 默认 pipeline=legacy |
| [client/ParseTimeline.jsx](../client/src/ParseTimeline.jsx) | 大纲独立显示、AskPanel、索引状态 | report 为空也要显示大纲 |
| [client/src/parseTask.js](../client/src/parseTask.js) | ask/reindex API | 错误信息中文 |
| 测试/脚本/文档 | 单测、Qdrant/embedding 替身、集成脚本、backlog/notes | 验收后同步更新 |

## 6. Codex 实施顺序

Phase 0–1 的代码已接入并通过隔离服务验收。下面保留逐项复现清单。一段 32 分 48 秒中文课的 20 题四组检索对照已完成。[真实 BGE-M3 实测及逐题证据](evidence/bge-m3-transformer-zh/report.md)。[本次验收记录](development-backlog.md#2026-12-01-时间轴问答验收)

> 原则：每一步都能单独运行、单独回滚；不要一次性把 legacy 换成 timeline。  
> 工作目录已初始化 Git。用 git diff 和测试核对改动；本地密钥、运行数据、依赖和构建产物沿用仓库忽略规则。

### Phase 0：只加数据模型和装配器，不改线上行为

- [ ] **T0 迁移与记录类型**
  - 新增 `V5__timeline_outline.sql`；
  - 新增 `TimelineEntry` / `TimelineSource` record；
  - `parse_task` 增加 `pipeline`，索引版本、状态及租约保存在 `parse_index_job`；
  - `VideoChapter` 增加 `keywords`，保留旧 6 参数构造器；`keywords == null` 归一化为 `List.of()`；
  - 验收：`./mvnw -s .mvn/central-settings.xml test` 编译通过，旧测试不变。

- [ ] **T1 `TimelineAssembler`**
  - 输入 `duration`、`VideoContext`、可选 `Map<Integer,String> descriptions`；
  - 目标 10 秒，源驱动；30 秒 ASR 单独成行；帧/OCR 并入其时间范围；
  - 不重复 ASR 文本；`src` 至少 1 项；`seq` 连续；
  - 验收单测：30 秒 ASR + 3 帧、两个连续 ASR、静默帧段、边界帧、空 text、`end>start`。

- [ ] **T2 `TimelineStore`**
  - `save` 批量插入；`between`；`rows`；`all`；
  - 按时间/章节读行，供 `LuceneBm25Index` 建索引；
  - 验收：MySQL 集成测试（参考 [ChapterStorageIntegrationTest](../server/src/test/java/com/videotrace/parse/ChapterStorageIntegrationTest.java)）；时间过滤、generation 过滤、章节映射。

- [ ] **T2.5 Embedding + Qdrant + IndexService**
  - `EmbeddingClient`：OpenAI-compatible `/v1/embeddings`，批量、重试、维度校验；
  - `QdrantIndex`：collection 初始化、payload 索引、upsert、search、delete；
  - `IndexService`：timeline 行映射 `chapter_index`、章节向量、批量 embed、幂等 upsert、`index_status`；
  - 测试替身：本地 HTTP embedding 替身 + 内存版 QdrantIndex（或 Testcontainers Qdrant）；不要在单测里连真实 Qdrant；
  - 验收：重复索引同一批文本，embedding 调用数为 0；模型/维度变化会重建；Qdrant 失败时任务仍 `SUCCEEDED`、`index_status=FAILED`。

- [ ] **T2.6 Lucene BM25**
  - `LuceneBm25Index`：`ByteBuffersDirectory` + `CJKAnalyzer` + `BM25Similarity(1.2,0.75)`；
  - 文档字段：`seq`（stored）、`chapter_index`（IntPoint + stored）、`text`（TextField）；
  - `Bm25IndexCache`：按 `taskId:generation` 缓存，旧索引 close，进程重启从 MySQL 重建；
  - 查询：`QueryParser` + 章节 `IntPoint` 过滤，top 12/20；把构建接入 `IndexService`，在 Qdrant 之前构建；
  - 验收单测：精确数字/专名命中、同义改写交给向量通道、章节过滤、重复查询稳定、索引重建后 close。

- [ ] **T3 `OutlineGenerator`**
  - BatchPlanner + Map + Reduce + 校验 + fallback；
  - 步骤键 `outline-b-*` / `outline-r-*`；
  - 验收单测：13 批 / 24 批、目标章节数、覆盖无空洞、无效 JSON 重试、reduce 失败 fallback、旧任务无 keywords。

- [ ] **T4 `TaskStore.succeedWithTimeline`**
  - 抽公共 `validateCoverage`；
  - 同一事务写 task 状态、`parse_evidence`、`parse_chapter`、`parse_timeline`；
  - 事务内持久化索引作业；验收提交后退出、租约到期接续、并发重建及索引版本升级，核对 ASR 调用数不增加。
  - `submit` 增加 pipeline 参数时保留旧 3 参数重载（默认 `legacy`），避免现有测试和调用点全部改；
  - 集成测试的 Spring 上下文要注册 `TimelineStore` Bean；
  - 失败/竞争时回滚，worker 丢弃帧；
  - 验收：集成测试覆盖成功、重复发布、时间不连续、timeline 插入失败回滚。

### Phase 1：MVP 可问

- [ ] **T5 pipeline 分支**
  - `ParseWorker.publishTimeline`：`parser.parse(..., no-op OCR 或保留 OCR)` → assembler → outline → `succeedWithTimeline` → `IndexService`；
  - `DeepSeekSettings` 增加 pipeline 和 `tl-v1-…` 解析版本；
  - `ParseQueueVersionTest` 增加 timeline 版本隔离；
  - 更新 `ParseWorkerTest` 的构造参数（新增 assembler/outline/index 依赖）；
  - `resume` 对 timeline 的 `FAILED` 任务通用化（见 3.7），保留检查点；
  - 验收：`VT_PARSE_PIPELINE=timeline` 跑 9 秒样例，得到 timeline + 1 章大纲；legacy 测试全绿；大纲失败后 resume 不重复 ASR。

- [ ] **T6 `RetrievalService`**
  - 精确时间用 MySQL 直接取行；其他问题按章节向量 top 3 + 确定性评分融合 + top 2 + fallback。
  - step 2：Qdrant dense top 12 + Lucene BM25 top 12 + RRF → top 8 + 邻居 → 12 行；
  - Qdrant 失败降级 Lucene BM25；Lucene 失败降级 Qdrant；两路都空时取章节内时间行；
  - 验收单测：标题命中、同义改写、精确数字、时间查询、章节边界、大纲未命中、空结果、Qdrant 超时降级。

- [ ] **T7 `QaService` + API**
  - `ReportChat.askOnce`；`QaService` 文本答案 → 简化补帧（视觉词/`needsFrames`，最多 2 帧）→ 引用校验；
  - `ParseLimits.qa` + `ParseLimits.embedding`；`POST /ask`；`POST /reindex`；错误码；
  - `indexStatus != READY` 时降级 Lucene BM25（`dense=false`），不阻断问答；Qdrant/embedding 失败都走 BM25 兜底；
  - `ParseController` 增加 `QaService` 参数时，同步更新 `ChapterStorageIntegrationTest` 的两处构造；保留旧接口字段；
  - 验收单测：正常答案、非法引用过滤、`needsFrames`、最多 2 次调用、409/429/503。

- [ ] **T8 页面**
  - 大纲在 `report=null` 时显示；`AskPanel`；索引状态/重试；`parseTask.js`；
  - 验收：`npm test` + 手动跑通一次提问；旧任务报告不回归。

- [ ] **T9 集成验收**
  - 新增 `scripts/verify-timeline.py`（或扩展现有 [verify-deepseek.py](../scripts/verify-deepseek.py)）；
  - HTTP 替身返回 ASR、outline、answer、embedding；集成验收使用固定版本的真实 Qdrant 容器及真实 Lucene，显式时间题校验 query embedding 调用数为零。
  - 验证 timeline 行数/时间/src、章节覆盖、向量命中、BM25 精确命中、RRF 融合、提问引用、重复提交不新增调用；
  - 验收：后端回归、前端测试和真实 Qdrant 端到端脚本通过。按 §7.3 输出四组检索对照，单列语义服务替身与真实模型的结果。

### Phase 2：视觉描述与补帧调优

- [ ] **T10 VLM 帧描述**
  - 复用 4 帧/批；输出 `{frameId, description, text}`；
  - 把 description 写入 timeline，text 继续作为 OCR 证据；
  - 保留独立 OCR 开关，便于对比质量；
  - 验收：9 秒样例描述非空；同一批 4 帧编号完整；失败可重试；调用次数与 OCR 同量级。

- [ ] **T11 补帧降频**
  - 帧描述上线后，收紧 `VisualIntent`：有描述且答案已包含视觉信息时不再取帧；
  - 保持最多 2 帧/2 次调用；
  - 验收：文本题不取帧；视觉题取帧；帧读取失败退回文本答案；trace 计数正确；补帧率降到 30% 以下。

- [ ] **T12 抽帧兜底**
  - 在现有 scene select 后加“最大间隔”条件（建议 15 秒），避免静态画面只有首帧；
  - 不改 scene 阈值默认值；
  - 验收：静态样例在 60 秒内至少 4 帧；切镜样例不爆帧；FFmpeg 命令有单测/集成验证。

### Phase 3：可选，不要现在做

- [ ] **T13 append-only 增量可见**
  - `parse_task.visible_seq`；读侧只读 `seq <= visible_seq`；
  - generation 切换时旧行不可见；失败回滚/清理；
  - 只在 Phase 1/2 稳定后做。

- [ ] **T14 报告下线决策**
  - 用 eval 对比“大纲 + Q&A”是否覆盖原报告需求；
  - 决定后再删 `DeepSeekReports` / `parse_chapter_section`；不要和 timeline 改造混在一起。

## 7. 验收与评测

### 7.1 必跑命令

```sh
python3 scripts/make-parse-fixtures.py /tmp/videotrace-fixtures
(cd server && VT_PARSE_FIXTURES=/tmp/videotrace-fixtures ./mvnw -s .mvn/central-settings.xml test)
(cd client && npm test)
```

timeline 集成环境：

```sh
VT_PARSE_PIPELINE=timeline VT_QA_DEBUG=true VT_PARSE_WINDOW_SECONDS=3 VT_PARSE_FRAMES_PER_WINDOW=1 \
VT_PARSE_PROVIDER=deepseek \
DEEPSEEK_API_KEY=contract-test \
VT_EMBEDDING_BASE_URL=http://127.0.0.1:29100/v1 \
VT_EMBEDDING_MODEL=bge-m3 \
VT_EMBEDDING_DIM=1024 \
VT_QDRANT_URL=http://127.0.0.1:29333 \
java -jar server/target/videotrace.jar \
  --server.port=29090 \
  --videotrace.deepseek-base-url=http://127.0.0.1:29092
```

`29100` 是验收脚本启动的 embedding 替身，`29333` 是测试 Qdrant。也可以直接用 `compose.yaml` 里的 Qdrant + Ollama。具体 MySQL/Redis/MinIO/RocketMQ 测试实例准备方式沿用[开发清单](development-backlog.md)的“复现 DeepSeek 接口联调”一节。

启动独立服务后运行 `python3 scripts/verify-timeline.py --fixtures /tmp/videotrace-fixtures`。脚本在回环端口提供 ASR、问答及向量替身，通过已启动的真实 Qdrant 校验命中的行号。生产模型质量需要另外评估。

### 7.2 指标

| 指标 | 目标 | 说明 |
| --- | --- | --- |
| 大纲章节召回 @2 | ≥ 90% | 人工标注问题所属章节，step 1 选中的 1~2 章是否包含 |
| timeline 行召回 @12 | ≥ 80% | 人工标注答案所在时间段，step 2 是否召回 |
| 四组检索对照 | 同一批题、相同返回预算 | 比较 recall@5/10、MRR@10 与最终证据覆盖率，逐项记录差异和失败样例 |
| 引用有效率 | 100% | 返回的 `seq` 必须属于输入材料，时间来自 DB |
| 答案正确率 | ≥ 70% | 20~30 题人工/裁判模型评估；这是 MVP 目标，不是承诺 |
| 补帧率 | Phase 2 ≤ 30% | `framesFetched > 0` 的提问占比；v1 有描述缺失，先记录实测值，不设硬门槛 |
| 作答模型调用/题 | ≤ 2 | 包括文本重试、视觉补帧；embedding 请求、重试和缓存命中另计 |
| 在线 p95 | ≤ 8s | 本地/替身环境；真实供应商单独记录；embedding + Qdrant 目标 < 300ms |
| 离线大纲调用 | 2 小时 ≤ 30 次 | 约 24 次 Map + 1 次 Reduce，不含重试 |
| 离线 embedding 调用 | 2 小时 ≤ 30 批 | 约 720 行 / 32 行一批 + 12 章；不含重试 |
| Lucene 索引构建 | 2 小时 ≤ 1 秒 | 720 行内存索引；不含首次 JVM 预热 |
| BM25 查询 p95 | ≤ 20 ms | 720 行内存倒排；本地测试 |
| 索引构建 | 2 小时 ≤ 2 分钟 | 本地 BGE-M3 + Qdrant；失败可重试、可跳过未变化点 |
| legacy 回归 | 100% 通过 | 旧报告、恢复、限流、发布事务 |

这些是验收目标，不是实测值。实际数字必须记入[开发清单](development-backlog.md)，并把已实现的取舍写入[面试技术笔记](interview/technical-notes.md)；不要在没有数据时写成结论。

### 7.3 评测集

至少 20 题，覆盖：

- 全局/跨章总结；
- 单章事实；
- 精确数字或专名；
- 时间定位（“第 47 分钟讲了什么”）；
- 同义改写（“增长数字” vs “收入提升”）；
- 视觉题（图表、界面、动作）；
- 不可回答/材料不足题。

每题记录：期望章节、期望时间段、参考答案要点、是否必须看图。先用一段 30~60 分钟、有已知台词和屏幕文字的中文视频；现有 9 秒样例只能验流程，不能验质量。

同一份已发布时间轴、同一批人工标注及相同的每路 top 12、融合 top 8、最终 12 行 / 5000 字预算，运行四组：

| 模式 | 检索范围 | 排名 |
| --- | --- | --- |
| `BM25_ONLY` | 全片 | Lucene BM25 |
| `DENSE_ONLY` | 全片 | Qdrant dense |
| `HYBRID_GLOBAL` | 全片 | 两路 RRF |
| `HYBRID_ROUTED` | 线上自适应范围：总结或跨章用全片，普通问题先选章，未命中回全片 | 两路 RRF |

前三组衡量向量和关键词的互补，后两组衡量章节路由的影响。生产默认使用第四组。显式时间题独立验证目标落在引用区间、向量查询次数为零。跨章题对每处必需证据分别打标；无答案题独立统计。每组在扩邻居前保留相关性顺序，用前十条算 recall@5、recall@10、MRR@10，再用送入模型的材料算证据覆盖。向量故障或服务替身应清楚标明，真实模型的语义质量留给真实语料测量。答案正确率和引用能否支撑原话另做人工核对。

评测脚本通过调试接口 `POST /api/parse-tasks/{id}/retrieve` 读取原始排名、各通道实际返回的行号和最终上下文。标注文件每行包含 `q`、`type`、`gt_ranges`。例如 `{"q":"项目在哪一季开始？","type":"fact","gt_ranges":[[72,72]]}` 用原片第 72 秒标记证据位置。跨段题可提供多个区间；`type=explicit_time` 用于时间题；无答案题用空区间数组。

```sh
python3 scripts/eval-timeline.py --base-url http://127.0.0.1:29090 \
  --task-id 42 --questions questions.jsonl --source-label BGE-M3 --output results.json
```

## 8. 不做清单

- 不引入 Milvus、Elasticsearch、pgvector；向量库只用 Qdrant，BM25 用嵌入式 Lucene。团队已有 Milvus 时可替换 Qdrant，但不要同时上两套；
- 不做说话人分离（diarization）、音频事件检测；
- 不建独立场景检测表；
- 不引入 workflow DAG 引擎；现有 Java 编排足够；
- 不在 v1 删除报告、Critic 或 `parse_chapter_section`；
- 不做逐句 evidence 的新模型；在线引用用 timeline `seq`；
- 不做“边上传边问”；
- 不做多轮对话、查询改写、流式输出；
- 不让 LLM 参与 step 1/2 的路由与召回；
- 不新增 Python 服务；embedding 用 Ollama 或云端 OpenAI-compatible 接口；
- 不升级 Spring Boot / MySQL；新增依赖只允许 Lucene、Qdrant 客户端和 embedding 相关的最小依赖。

## 9. 本轮采用的五项决定

| # | 决定 | 我的建议 | 影响 |
| --- | --- | --- | --- |
| 1 | 产品目标是 Q&A 优先还是报告优先 | **Q&A 优先，报告冻结** | 决定 UI 主入口和是否继续投入 Critic |
| 2 | ASR 时间精度 | **v1 接受 30 秒级，先 eval** | 决定“第 47 分钟”的验收容差；不够再加对齐/换供应商 |
| 3 | append-only 是否现在做 | **现在只留 schema，不做增量可见** | 决定是否要改发布事务和读侧一致性 |
| 4 | 默认 pipeline 何时切换 | **验收后单独切，先 legacy** | 决定旧报告用户是否立即受影响 |
| 5 | 检索栈选型 | **Qdrant + BGE-M3 + Lucene BM25；v1 不上 ES/Cross-Encoder** | 决定向量容器/embedding 与 Lucene 依赖；BM25 用嵌入式 Lucene，不上集群 |

先交付 Phase 0–1 并记录验收结果。Phase 2 根据真实视频评测决定投入顺序。

多轮会话、记忆和上下文组装的下一步见[Agent 记忆与多轮问答实施计划](agent-memory-plan.md)。

## 10. Codex 执行规则

1. 先读本文、[video-agent-design.md](video-agent-design.md)、[development-backlog.md](development-backlog.md) 和对应源码，不要凭标题猜实现。
2. 在当前 Git 工作目录开发；提交前检查忽略规则和变更清单，保护本机密钥。
3. 每个任务单独可运行；先加测试，再改行为；不要一次性切换默认 pipeline。
4. 保留 legacy 分支和现有 API 字段；新增字段用可空/默认值，避免旧任务反序列化失败。
5. 不升级 Spring Boot/MySQL；新增依赖只允许 Lucene、Qdrant 客户端和 Spring AI embedding 相关的最小依赖，不要引入 ES/Solr 客户端。
6. 不为了“10 秒整齐”重复 ASR 文本或伪造时间；所有时间来自原始媒体。
7. 不在 step 1/2 调用 LLM；在线模型调用只出现在最终作答和可选补帧。
8. 所有错误信息用中文，和现有接口风格一致；不要把供应商响应体透传给用户。
9. 没有 eval 数据就不写“70%”“5 分钟”“成本降低 X 倍”；把目标写成目标，把实测写进 backlog。
10. 完成后更新 README 的解析流程、开发清单的验收记录；实现稳定后再更新面试技术笔记，附代码和实测。

## 附录 A：三个 prompt 模板

### A.1 批次摘要（Map）

```text
你是视频时间轴摘要器。输入是同一视频连续时间段的带时间戳文本。
用中文概括这段讲了什么，列出 3-6 个可用于检索的主题词/实体。
不要引入输入没有的事实，不要输出时间。
返回 JSON：{"summary":"...","keywords":["..."]}
```

### A.2 大纲合并（Reduce）

```text
你是视频大纲编辑。输入是连续批次的摘要，每批有 batchId/start/end。
把连续批次合并成 target 章，必须从第 0 批到最后一章连续覆盖，不重叠、不留空。
只能使用输入中的 batchId 范围，不要编造时间。
返回 JSON：{"chapters":[
  {"firstBatch":0,"lastBatch":2,"title":"...","summary":"...","keywords":["..."]}
]}
```

### A.3 在线作答

```text
你是视频问答助手。只使用给定的大纲和时间轴片段回答。
每条事实后用 [#序号] 标注引用，序号只能来自材料；不要编造时间、数字、画面内容。
材料不足时直接说“现有材料不足以回答”，并说明缺什么。
返回 JSON：{"answer":"...","citations":[12,15],"needsFrames":[12]}。
```

## 附录 B：一个最小 timeline 示例

```json
[
  {
    "seq": 0,
    "startSeconds": 0.0,
    "endSeconds": 30.0,
    "text": "讲者介绍本季度收入增长，画面出现柱状图。Q3 收入 +56K。",
    "src": [
      {"type": "ASR", "id": "T0"},
      {"type": "FRAME", "id": "F0", "frameIndex": 0},
      {"type": "FRAME", "id": "F1", "frameIndex": 1},
      {"type": "OCR", "id": "O1", "frameIndex": 1}
    ]
  },
  {
    "seq": 1,
    "startSeconds": 30.0,
    "endSeconds": 60.0,
    "text": "讲者解释增长来自新客户，画面切换到地区分布。",
    "src": [
      {"type": "ASR", "id": "T1"},
      {"type": "FRAME", "id": "F2", "frameIndex": 2}
    ]
  }
]
```

对应大纲：

```json
[
  {"index": 0, "startSeconds": 0.0, "endSeconds": 60.0,
   "title": "本季度收入与增长来源", "summary": "收入增长、Q3 数据与地区分布。",
   "keywords": ["收入", "Q3", "增长", "地区"]}
]
```

这个例子里，`seq 0` 是 30 秒 ASR 行，`seq 1` 是下一段 ASR；帧和 OCR 没有单独占一行，但都能通过 `src` 回查。step 2 命中 `seq 0` 时，引用时间就是 0–30 秒，而不是伪造的 10 秒。

## 附录 C：面试怎么讲这套 RAG

不要从“我用了 Qdrant”开始，按这条线讲：

1. **问题**：两小时视频，整片塞给模型不现实；用户还要能定位到具体时间。
2. **切块**：按 10~30 秒把 ASR、画面描述、OCR 合成 timeline 行，每行带 `start/end/src`；不重叠，检索时用邻居扩展补上下文。
3. **索引**：BGE-M3 生成 1024 维向量，写 Qdrant；同时用 Lucene 建内存 BM25 索引。Qdrant 存向量和元数据，正文留 MySQL。
4. **两阶段检索**：先章节向量路由，把候选从两小时缩到十几分钟；再在候选章节里做 dense + BM25 召回，RRF 融合，取 8 条并扩展邻居。
5. **生成**：只把选中的几行和章节摘要交给模型，要求引用 `seq`；缺视觉细节才取最多 2 张原图。
6. **工程**：索引是派生数据，有 `PENDING/READY/FAILED`；失败可重建，Qdrant 挂了降级 Lucene BM25；embedding 有缓存和令牌桶。
7. **评测**：同一组标注，比较全片 BM25、全片向量、全片混合以及按问题范围路由的混合检索；分别记录检索排名、送入模型的证据覆盖和引用质量。

如果面试官追问“为什么不用 Milvus”：当前单条视频几百个 chunk、单机单用户，Qdrant 的 payload filter 和单容器部署更合适；Milvus 的分布式能力在这里用不上。如果团队已有 Milvus，`QdrantIndex` 换成 Milvus 实现即可，检索层接口不变。

如果追问“为什么不上 ES”：Lucene 就是 ES 的底层引擎；当前只需要嵌入式 BM25，不需要 ES 的分片、集群和运维。数据量到百万级或多实例，再把 Lucene 索引换成 ES。

如果追问“为什么还要 BM25”：向量对 `+56K`、`Q3`、人名、缩写这类精确 token 不稳定；BM25 是互补，不是备胎。RRF 让两路排名直接融合，不需要调分数权重。

