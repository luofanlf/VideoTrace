# VideoTrace Agent 记忆与多轮问答实施计划

> 日期：2026-12-01
> 状态：Phase A 已通过单轮门槛，Phase B、C 已实现并完成本机验收。
> 目标：把当前单轮 RAG 问答升级为“绑定视频任务、刷新后可恢复、能理解追问”的受控 Agent。
> 非目标：不引入 ReAct、自主工具规划、跨视频记忆或新的 Agent 框架。

## 执行记录（2026-12-01）

- **Phase A。** 32 分 48 秒课程的 20 题中，含大纲组答对 18 题，38 条引用均有效且有语义支撑。预注册的全片补充题多答出一个有引文支持的要点。两道跨章题持平。[单轮对照](evidence/qa-context-transformer-zh/report.md)
- **Phase B。** V6 按任务和解析代次保存消息与引用。React 支持刷新恢复、追问及 409 后手动重试。10 组对话 20 轮全部恢复，8 道指代追问召回预期证据 7 道。全组最终答对 8/10；跨章漏召回的修复另行复核。[多轮验收](evidence/qa-memory-transformer-zh/report.md)
- **Phase C。** 第 7 轮起生成抽取式摘要，V7 记录当前话题起始轮。13 轮对照中，有摘要组在最后一轮答回首轮事实并引用原文，最大上下文 4,122 字符。具名旧话题切换在第 8 轮的失分与修复重放分别留档。[长对话与修复记录](evidence/qa-memory-transformer-zh/report.md#十三轮摘要对照)

下文保留实施前的架构判断、阶段设计与验收口径。

## 0. 一句话结论

当前检索已经能工作，但 [QaService](../server/src/main/java/com/videotrace/parse/QaService.java) 的上下文只有“问题 + 12 行时间轴”，没有大纲、没有历史、没有持久化。下一步不是先写聊天窗口，而是：

1. **Phase A：ContextBuilder + 单轮答案评测。** 把 RAG 结果按“大纲 / 证据 / 范围”结构化，先证明单轮答得对。
2. **Phase B：持久化会话 + 最近记忆。** 保存消息、上一轮证据和追问状态；刷新后继续聊。
3. **Phase C：滚动摘要 + 追问加固。** 长会话不线性膨胀；需要时再加小 rewrite。

Agent 的编排是显式 Java 状态机；Spring AI 只负责模型调用，不用 Spring AI 的 `ChatMemory` 或 Agent 框架。

## 1. 当前实现与缺口

Codex 已经交付单轮时间轴问答：

- [RetrievalService](../server/src/main/java/com/videotrace/parse/RetrievalService.java)：时间定位、章节路由、Qdrant dense + Lucene BM25、RRF、邻居扩展。
- [QaService](../server/src/main/java/com/videotrace/parse/QaService.java)：调 `retrieval`，拼 `问题 + 时间轴`，调模型，校验 `[#seq]`，视觉问题或 `needsFrames` 时补 2 张帧。
- [ParseController](../server/src/main/java/com/videotrace/parse/ParseController.java)：`POST /api/parse-tasks/{id}/ask`，无会话状态。
- [AskPanel.jsx](../client/src/AskPanel.jsx)：一次只显示一问一答，刷新即丢。
- [交付状态](delivery-status.md)：检索 16/16 找齐证据，但真实长视频的**答案正确率**还没评分。

当前上下文组装的问题：

| 问题 | 影响 |
| --- | --- |
| 只有检索行，没有章节大纲 | 全片总结、跨章综合没有全局视角 |
| 没有会话历史 | “刚才那个数字”无法理解 |
| 没有上一轮证据 | 指代追问只能重新检索，容易丢上下文 |
| 没有范围说明 | 模型不知道是单章、跨章还是全片 |
| 没有上下文预算 | 后续加历史后容易无界膨胀 |
| API 无 `conversationId` | 刷新后无法恢复会话 |

## 2. 目标架构

```text
POST /ask (question, conversationId?)
  → ConversationService
       ├─ 加载/创建会话
       ├─ 读最近 2~3 轮消息
       ├─ 取上一轮 citations 对应行
       ├─ QuestionResolver：判断是否追问，生成 retrievalQuery
       ├─ RetrievalService.retrieve
       ├─ ContextBuilder.build
       ├─ QaService.answer
       ├─ 引用校验
       ├─ [可选] 补帧再答一次
       ├─ 持久化 user + assistant
       └─ [可选] 更新滚动摘要
  → 返回 answer + citations + conversationId
```

模型只做一个受控决策：`needsFrames`。没有自由工具循环。

### 记忆分层

| 记忆层 | 存哪 | 怎么进 prompt | 生命周期 |
| --- | --- | --- | --- |
| 任务记忆 | `parse_timeline` / `parse_chapter` | 通过检索和章节大纲 | 解析版本内 |
| 当前轮证据 | `RetrievalService.Result.rows` | “本轮证据” | 当前轮 |
| 上一轮证据 | 上一轮 citations 的 `seq` 回表 | “上一轮证据”，最多 3 行 | 下一轮 |
| 最近会话 | `qa_message` | 最近 2~3 轮 | 持久化 |
| 摘要记忆 | `qa_conversation.summary` | 超过窗口后替代旧轮次 | 持久化 |

**上一轮回答不能直接当证据。** 必须用上一轮 citations 的 `seq` 回 MySQL 取原文，放进“上一轮证据”，并加入本轮 `visibleSeqs`。

### 为什么不用 Spring AI ChatMemory

模型调用继续用 Spring AI `ChatClient`；会话记忆用自研 MySQL：

- 绑定 `task_id + generation`，重新解析不串片；
- 保存 citations，刷新后可回看；
- 可审计、可做 token 预算；
- 不依赖进程内记忆，服务重启不丢。

Spring AI 只做模型抽象，不做记忆和编排。

## 3. ContextBuilder 设计

新增 `ContextBuilder`，纯函数、可单测。输入：

```java
record BuildInput(
    TaskStore.Task task,
    RetrievalService.Result retrieval,
    List<VideoChapter> allChapters,
    List<QaMessage> recentMessages,
    List<TimelineEntry> previousEvidence,
    String summary,
    String question
) {}
```

输出：

```java
record QaContext(
    String text,
    List<Integer> visibleSeqs,
    Set<Integer> frameSeqs,
    List<TimelineEntry> evidenceRows, // 当前证据 + 上一轮证据
    Stats stats
) {}

record Stats(int chars, int outlineChars, int historyChars,
             int currentRows, int previousRows, String route) {}
```

### Prompt 结构

```text
[视频]
时长 32:48；检索范围：第 3 章 12:00–18:00；模式：章节检索

[大纲·仅定位，不可引用]
第 3 章 12:00–18:00 ...
摘要：...

[会话摘要·仅理解，不可引用]
前几轮聊了残差连接、LayerNorm...

[最近两轮·仅理解指代，不可引用]
用户：...
助手：...

[上一轮证据·可引用]
[#281] [47:00,47:30) 语音+画面：...

[本轮证据·可引用]
[#301] [12:00,12:30) 语音+画面：...
[#302] [12:30,13:00) 语音：...

[问题]
...
```

规则：

- 只有“证据行”能进 `citations`；大纲、摘要、历史都不能引用。
- 证据按时间排序，不按检索分数排序。
- 来源标签由 `TimelineSource` 推导：`语音` / `画面` / `屏幕文字`；有帧加 `可回看画面`。
- 不暴露 BM25/Qdrant 分数、F/O/T 编号、原始 JSON。
- 上一轮证据去重后放在本轮证据之前；`visibleSeqs` 是两者并集。
- 全片总结、跨章综合不能用“top 12 行”代替全局大纲。

### 路由与大纲

| 路由 | 放入的大纲 | 证据 |
| --- | --- | --- |
| `EXPLICIT_TIME` | 时刻所在章，边界加相邻章 | 覆盖该时刻的行 |
| `CHAPTERS` | 选中 1~2 章 | 候选行 |
| `CROSS_CHAPTER` | 选中多章，逐章列标题 | 各章证据 |
| `GLOBAL_SUMMARY` | **全部章节**，紧凑摘要 | 少量代表行 |
| `GLOBAL_FALLBACK` | 全部章节标题 | 全片检索行 |

### 预算

```text
大纲        <= 800 字
会话摘要    <= 500 字
最近两轮    <= 1200 字
上一轮证据  <= 800 字
本轮证据    <= 4800 字（最多 12 行，每行 400 字）
问题        <= 500 字
总计        <= 8k 字，约 4k~5k tokens
```

截断优先级：

```text
本轮证据 > 上一轮证据 > 大纲 > 最近两轮 > 摘要
```

Phase A 先按字符数，不引入 tokenizer。

## 4. 持久化会话

### V6 迁移

新增 `V6__qa_conversation.sql`：

```sql
CREATE TABLE qa_conversation (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    generation BIGINT NOT NULL,
    summary MEDIUMTEXT NULL,
    summary_through_turn INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_conversation_task (task_id, generation),
    FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE qa_message (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    conversation_id BIGINT NOT NULL,
    turn_no INT NOT NULL,
    role ENUM('USER','ASSISTANT') NOT NULL,
    content MEDIUMTEXT NOT NULL,
    citations JSON NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_message_turn (conversation_id, turn_no, role),
    KEY idx_message_turn (conversation_id, turn_no),
    FOREIGN KEY (conversation_id) REFERENCES qa_conversation(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

v1 一个 `task_id + generation` 一个会话，`conversationId` 可选。以后要多会话，去掉唯一键并加标题。

### API

```http
POST /api/parse-tasks/{taskId}/ask
Content-Type: application/json

{
  "question": "刚才那个数字，讲者也念了吗？",
  "conversationId": 123
}
```

- `conversationId` 为空：取该任务当前会话，没有就新建。
- 响应：

```json
{
  "conversationId": 123,
  "messageId": 456,
  "answer": "...",
  "citations": [{"seq":281,"startSeconds":2820,"endSeconds":2850,"frameUrl":"..."}],
  "trace": null
}
```

- 恢复：

```http
GET /api/parse-tasks/{taskId}/conversation
```

返回当前会话和最近消息；没有会话返回 204。

- 可选分页：

```http
GET /api/conversations/{conversationId}/messages?before=...&limit=50
```

### 并发与事务

- 同一会话的写入用 `SELECT ... FOR UPDATE` 或 Redisson 锁串行化；
- user 和 assistant 消息在同一事务写入；
- `turn_no = max(turn_no)+1`，同一轮 user/assistant 共用；
- 模型失败不写消息，用户可重试；
- 会话绑定 `task_id + generation`，`ParseController` 校验任务已发布。

## 5. 追问解析（v1 不上 rewrite）

新增 `QuestionResolver`，纯规则：

```text
如果当前问题包含：
刚才 / 刚刚 / 上面 / 前面 / 这个 / 那个 / 它 / 这两者 / 继续 / 还有呢
或问题很短且明显省略
→ retrievalQuery = 上一轮用户问题 + " " + 当前问题
→ 同时把上一轮 citations 对应行放进“上一轮证据”
否则 → retrievalQuery = 当前问题
```

示例：

```text
上一轮：Q3 收入是多少？
本轮：刚才那个数字，讲者也念了吗？
retrievalQuery = "Q3 收入是多少？ 刚才那个数字，讲者也念了吗？"
```

同时把上一轮引用的 OCR/ASR 行放进上下文，模型就有数字可对照。

如果 Phase C 的 eval 显示指代召回不足，再加一个只输出 standalone query 的小 rewrite 调用；不要一上来就加。

## 6. Phase A：ContextBuilder + 单轮答案评测

**目标：不改 API、不加会话，只把单轮上下文做对并证明效果。**

### A0. 新增 `ContextBuilder`

- 新增 `ContextBuilder.java`、`QaContext.java`、`ContextStats.java`；
- 输入 `Task`、`RetrievalService.Result`、`List<VideoChapter>`、`question`；
- Phase A 不传 history/previousEvidence，留空参数；
- 输出 evidence 文本、`visibleSeqs`、`frameSeqs`、`evidenceRows`、字数统计；
- 单测：明确时刻、单章、跨章、全片总结、无结果、空大纲、超预算截断。

### A1. 路由化大纲

- 注入 `ChapterStore`；
- `GLOBAL_SUMMARY` 放全部章节紧凑摘要；
- `CHAPTERS` 放选中章节；
- `CROSS_CHAPTER` 放选中多章；
- `EXPLICIT_TIME` 放时刻所在章，边界加相邻章；
- 大纲只用于定位，不加入 `visibleSeqs`。

### A2. `QaService` 改用 ContextBuilder

- 删除 `QaService.context()` 的直接字符串拼接；
- 保留现有 `generate()`、引用校验、`needsFrames`、补帧逻辑；
- `SYSTEM` prompt 明确：大纲、摘要、历史只用于定位/理解指代，不能作为引用依据；引用只能来自证据行；
- `generate` 的 `visible` 使用 `QaContext.visibleSeqs`；
- 引用回表、补帧查找都使用 `QaContext.evidenceRows`，不能只看本轮 `result.rows()`；
- `Trace` 保留 `route`，增加 `contextChars`、`outlineChars`、`evidenceRows`。

### A3. 单轮答案评测

- 用 32 分钟样本和现有 20 题；
- 记录：答案正确率、引用有效、引用语义支撑、拒答、token、延迟；
- 目标：答案正确率 ≥70%，引用有效 100%，引用支撑 ≥90%；
- 不达标先修 ContextBuilder/检索，不进入 Phase B。

### A4. 文档与验收

- 更新 [开发清单](development-backlog.md) 的 Phase A 记录；
- 结果写入交付文档；
- 不在本阶段加会话表。

**Phase A 完成标准：** 20 题单轮答案评测有可复现记录；上下文包含正确的大纲和证据；旧 9 秒样例与现有测试不回归。

## 7. Phase B：持久化会话 + 最近记忆

**目标：刷新后继续聊；理解“刚才那个”这类追问。**

### B0. V6 表与 `ConversationStore`

- 新增 V6；
- `ConversationStore`：
  - `findOrCreate(taskId, generation)`；
  - `latest(taskId, generation)`；
  - `messages(conversationId, limit)`；
  - `appendTurn(conversationId, question, answer, citations)`；
  - `lastAssistantCitations(conversationId)`；
  - 事务 + 行锁。
- 单测/集成测试：刷新恢复、生成 turn_no、citations 回读、任务隔离。

### B1. `ConversationService` 与 API

- 新增 `ConversationService`；
- `POST /ask` 请求增加可选 `conversationId`；
- 响应增加 `conversationId`、`messageId`；
- `GET /parse-tasks/{taskId}/conversation` 返回当前会话和最近消息；
- `GET /conversations/{id}/messages` 可选分页；
- 保留旧的无 `conversationId` 调用兼容。

### B2. 最近记忆进 ContextBuilder

- 最近 2~3 轮消息进“最近两轮”；
- 上一轮 citations 的 `seq` 回表，进“上一轮证据”；
- `visibleSeqs` 加入上一轮证据；
- `frameSeqs` 合并；
- 历史/摘要不加入 `visibleSeqs`；
- 预算按 Phase A 的优先级截断。

### B3. `QuestionResolver`

- 规则判断追问；
- 追问检索 query = 上一轮用户问题 + 当前问题；
- 不调用 LLM；
- 单测：代词、短问、新话题、空历史、跨章追问。

### B4. 前端恢复

- [AskPanel.jsx](../client/src/AskPanel.jsx) 从单个 `result` 改为 `messages[]`；
- 挂载时 `GET /parse-tasks/{id}/conversation`；
- 提问后追加 user/assistant；
- 刷新后恢复当前会话；
- 引用仍可跳时间轴/原帧；
- 前端测试：恢复、追加、错误、409。

### B5. 多轮评测

- 10 组对话：
  - “刚才那个数字，讲者也念了吗”
  - “那 LayerNorm 呢”
  - “不是这个，是前一个”
  - 新话题不串旧证据
  - 刷新后继续
  - 跨章追问
  - 材料不足拒答
- 目标：追问记忆召回 ≥80%，跨任务串话 0，引用有效 100%，p95 延迟 ≤10s。

**Phase B 完成标准：** 刷新后历史还在；追问能用到上一轮证据；新话题不污染；引用仍全部来自可见行；10 组多轮评测有记录。

## 8. Phase C：滚动摘要 + 追问加固

**目标：长会话不线性膨胀；摘要不成为新事实来源。**

### C0. 滚动摘要

- `qa_conversation.summary` 和 `summary_through_turn` 已存在；
- 超过 6 轮后，把“最近 2 轮之前”的消息生成 ≤500 字摘要；
- 每 2~4 轮更新一次；
- 摘要生成失败保留旧摘要，不阻塞回答；
- 摘要只用于理解，不加入 `visibleSeqs`；
- 单测：摘要触发阈值、失败保留、预算截断。

### C1. ContextBuilder 接入摘要

- prompt 增加“会话摘要”；
- 预算不够时先截断摘要，再截断历史；
- 不把摘要内容当证据。

### C2. 可选 rewrite

- 仅当多轮 eval 显示指代召回不足时启用；
- 新增 `QuestionRewriter`，只输出 standalone query；
- 每次追问最多 1 次 rewrite；
- 开关 `videotrace.qa.rewrite=false` 默认关闭；
- rewrite 失败回退到规则 query。

### C3. 长会话评测

- 12 轮以上对话；
- 关键事实不丢；
- 摘要不引入新事实；
- token 不随轮数线性增长；
- 引用仍 100% 有效。

**Phase C 完成标准：** 12 轮会话仍能正确回答早期事实；摘要和最近轮次共同工作；上下文 p95 ≤8k 字符；无跨任务/跨版本串话。

## 9. 评测与验收

### 单轮（Phase A 门槛）

| 指标 | 目标 |
| --- | --- |
| 答案正确率 | ≥70% |
| 引用有效 | 100% |
| 引用语义支撑 | ≥90% |
| 拒答质量 | 2 道材料不足题不编造 |
| 上下文 p95 | ≤8k 字符 |

### 多轮（Phase B/C）

| 指标 | 目标 |
| --- | --- |
| 刷新恢复 | 100% |
| 追问记忆召回 | ≥80% |
| 跨任务/跨版本串话 | 0 |
| 引用有效 | 100% |
| 每轮模型调用 | ≤2（摘要/rewrite 另计） |
| 多轮 p95 | ≤10s |

### 消融

- rows-only vs rows+outline；
- 无历史 vs 最近两轮；
- 无上一轮证据 vs 有上一轮证据；
- 无摘要 vs 有摘要。

记录 token、延迟、答案正确率、引用支撑率。没有数据前不写“记忆提升了 X%”。

## 10. 不做清单

- 不引入 LangChain4j、LangGraph 或 Spring AI Agent 框架；
- 不用 Spring AI `ChatMemory` 存正式会话；
- 不做自主 ReAct、多工具规划；
- 不做跨视频/跨用户长期记忆；
- 不做多会话列表（v1 一任务一会话）；
- 不做流式输出；
- 不把历史回答直接当证据；
- 不把摘要加入 `visibleSeqs`；
- 不新增向量记忆或用户画像。

## 11. 风险与待确认

| 风险 | 处理 |
| --- | --- |
| 单轮答案质量未验证 | Phase A 先跑 20 题，未过线不进 B |
| 全片总结用 top 12 行覆盖不足 | ContextBuilder 放全部章节摘要 |
| 摘要幻觉 | 摘要只用于理解，不作引用；保留原文消息 |
| 并发写同一会话 | 行锁/Redisson 锁，事务写 user+assistant |
| 历史长度膨胀 | 最近 2~3 轮 + 摘要 + 8k 字符预算 |
| 追问规则误判 | v1 先记录 query，eval 后再决定 rewrite |
| 跨任务串话 | 会话绑定 `task_id + generation`，查询校验 |

需要拍板：

1. 一任务一会话是否够用？建议 v1 是。
2. 滚动摘要是否 Phase C 必做？建议是，但先做最近两轮。
3. 多轮评测由人工评分还是 LLM 裁判？建议人工抽检 + 裁判初筛。
4. rewrite 默认关闭，是否接受？建议接受，先看规则效果。

## 附录 A：Phase A ContextBuilder 最小模板

```text
[视频]
时长 {duration}；检索范围：{scopeLabel}；模式：{route}

[大纲·仅定位，不可引用]
{chapters}

[本轮证据·可引用]
[#<seq>] [<mm:ss>,<mm:ss>) <sourceLabel>：<text>

[问题]
{question}
```

Phase B 插入：

```text
[会话摘要·仅理解，不可引用]
[最近两轮·仅理解指代，不可引用]
[上一轮证据·可引用]
```

Phase C 只在超过 6 轮后启用摘要。

## 附录 B：代码接入点

| 位置 | 改动 |
| --- | --- |
| [QaService](../server/src/main/java/com/videotrace/parse/QaService.java) | 使用 ContextBuilder；增加 memory 重载；保留引用/补帧 |
| 新增 `ContextBuilder` | 路由化大纲、证据、预算、trace |
| 新增 `ConversationStore` | V6 表、消息、citations、当前会话 |
| 新增 `ConversationService` | 加载/创建会话、调用 QaService、持久化、摘要 |
| 新增 `QuestionResolver` | 追问判断和 retrievalQuery |
| [ParseController](../server/src/main/java/com/videotrace/parse/ParseController.java) | `conversationId`、会话恢复、响应包装 |
| [AskPanel.jsx](../client/src/AskPanel.jsx) | 消息列表、恢复、追问 |
| [parseTask.js](../client/src/parseTask.js) | `askTask` 增加 conversationId；`readConversation` |
| [V6 migration](../server/src/main/resources/db/migration/) | `qa_conversation`、`qa_message` |
| [QaServiceTest](../server/src/test/java/com/videotrace/parse/QaServiceTest.java) | 适配 ContextBuilder/会话；保留引用校验回归 |
| 新增测试 | `ContextBuilderTest`、`ConversationStoreTest`、`ConversationServiceTest`、`QuestionResolverTest` |
| 评测脚本 | 单轮 20 题答案评测 + 多轮 10 组对话记录 |

## 附录 C：Phase A 完成后的判断

Phase A 结束后只看三件事：

1. 20 题答案正确率是否 ≥70%；
2. 引用是否全部来自可见证据，且语义支撑是否 ≥90%；
3. 全片总结/跨章题是否因为大纲进入上下文而改善。

三项都过，才进入 Phase B。否则先修 ContextBuilder 和检索，不要用会话记忆掩盖上下文问题。
