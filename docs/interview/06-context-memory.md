# 06 上下文与记忆管理

> **电梯陈述（30 秒）**：会话不是「把历史全塞进去」，而是三层按需取：最近两轮对话只用来理解指代；上一轮被引用的证据按 seq 回表重读，仍可引用；更早的轮次压成 500 字的抽取式摘要，只用于理解、不可引用。会话绑定 `taskId + generation`，换解析代次就换会话。追问会改写检索词，话题切换会重算 `topicStart`，首轮事实回溯能跨过中间话题拿回第一轮。上下文拼装上限 8k 字符，另外有一套 token 预算和 L1–L3 压缩做观测，但实测降本不达标，默认关闭。

对应简历条目：

> 上下文与记忆管理：围绕视频任务构建会话级三层记忆——最近两轮对话、上一轮引用证据（按 seq 回表重读）、滚动抽取式摘要；会话绑定 taskId + generation，支持刷新恢复、追问改写、话题切换和首轮事实回溯。

---

## 1. 链路

```
POST /ask {question, conversationId}
  └─ ConversationService.ask
       ├─ 开启 REQUIRES_NEW 事务
       ├─ store.lock(task, conversationId)        ← 同一会话行锁，串行化
       ├─ 查最近 4 条消息（2 轮）→ turnNo
       ├─ QaNotice：问的是不是上一轮的提示语？→ 直接解释，不检索
       ├─ ChatIntent.isSocial？ → 闲聊回复（不读视频）
       ├─ ChatIntent.needsSemanticCheck？ → 一次模型判断 social/video（计入 2 次预算）
       ├─ 视频轮：最近 4 条视频消息 → videoTurnNo、上一问
       ├─ QuestionResolver：
       │    ├─ isFollowUp？ → 改写检索词 = 上一问 + 当前问
       │    ├─ refersToFirstTurn？ → 回溯首轮
       │    └─ shiftsScope？ → 只搜当前问（不拼上一问）
       ├─ topicStart：追问沿用原话题起点；新话题 = 当前视频轮
       ├─ 记忆组装（QaMemory）：
       │    ├─ recentMessages：topicStart 之后的最近 2 轮
       │    ├─ previousEvidence：上一条回答的 citations 取前 3 个 seq → timeline.evidenceBySeq
       │    └─ summary：ConversationSummary.forTopic(summary, topicStart, earliest)
       ├─ Agent 或 one-shot 作答
       ├─ 发布前复查 published(task, FOR SHARE)   ← 防「解析被重新发布」
       ├─ store.append：USER + ASSISTANT 两条消息（同 turn_no）
       └─ 事务提交后：summary 到期则 REQUIRES_NEW 压缩
```

### 1.1 三层记忆各自解决什么

| 层 | 内容 | 上限 | 能否引用 | 解决什么 |
| --- | --- | --- | --- | --- |
| 最近两轮 | `recentTopic(messages, topicStart)`，最多 4 条消息 | 1,200 字符 | ❌ 只理解指代 | 「它」「这两者」「那刚才那个」 |
| 上一轮证据 | 上一条回答的 citations 前 3 个 seq → 回表重读整行 | 800 字符 / 最多 3 行 | ✅ 可引用 | 「刚才那个数字是多少」 |
| 滚动摘要 | 每 3 轮把「最近 2 轮之前」的问答压成 500 字 | 500 字符 | ❌ 只理解 | 「我们前面聊过什么」 |

**关键设计：摘要和历史都标了「不可引用」**。只有 `[上一轮证据]` 和 `[本轮证据]` 两个 section 里的 `[#seq]` 能被模型引用。这样即使摘要写错，也不会变成「有引用的事实」。

### 1.2 追问改写

```java
static String retrievalQuery(String current, String previousQuestion) {
    if (RetrievalRoute.shiftsScope(current)) return current.strip();   // 话题已切换
    return isFollowUp(current, previousQuestion)
        ? previousQuestion.strip() + " " + current.strip()              // 拼上一问
        : current.strip();
}
```

- 「那它的输入是什么？」→ 拼成「Transformer 的结构是什么 那它的输入是什么」，检索能命中同一批行。
- 「刚才说的那个例子呢？」→ `FOLLOW_UP` 命中，拼上一问。
- 「换个话题，讲讲位置编码」→ `NEW_TOPIC` 命中，不拼；`topicStart` 重算。
- 「回到最开始那个问题」→ `refersToFirstTurn` 命中，`previous` 换成 `firstQuestion`，`topicStart` 允许回到第 1 轮。

### 1.3 topicStart：一条会话里的「话题段」

`qa_conversation.topic_start_turn` 记录当前话题从第几个视频轮开始。

- 新话题：`topicStart = videoTurn`（当前轮）。
- 追问：沿用上一轮的 `topicStart`；迁移后的旧会话用 `restoreTopicStart()` 从最近往前扫，遇到第一个「非追问」就是起点。
- 首轮回溯：如果 `topicStart > 1`，临时把 `topicStart` 设为当前轮，这样 `forTopic` 会包含第 1 轮。
- 存储：每次 `append` 都更新 `topic_start_turn`。

**为什么不用「滑动窗口」**：滑动窗口会把「上一轮」和「上上轮」混在一起，追问跨过话题边界时会带入无关上下文。`topicStart` 让「最近两轮」是**当前话题内的最近两轮**。

### 1.4 摘要：抽取式、滚动、可重试

```java
static boolean due(int completed, int cursor) {
    return completed > 6 && completed - 2 - cursor >= 3;
}
```

- **触发**：视频轮 > 6，且距上次摘要至少 3 轮；**永远跳过最近 2 轮**（它们还在「最近两轮」层里）。
- **抽取式**：不调模型，直接从问答里截取（问题/答案各占一半名额），去掉 `[#n]` 引用标记。好处是零成本、不会编；坏处是啰嗦、可能截断语义。
- **重建而非追加**：每次从固定选出的代表轮次重抽——第 1 轮、话题起点、中点、最近两轮之前等（`excerpts` 里的 `IN (1, (through+1)/2, through-1, through, topicStart)`），所以摘要不会随轮次累积膨胀，也不会重复叠加。
- **可重试**：`saveSummary` 带 `summary_through_turn = before` 的乐观条件；失败只记 warn，下一轮 `due` 仍为 true 会重试。
- **按话题过滤**：`forTopic(summary, topicStart, earliest)` 只保留「第 N 轮」且 `N >= topicStart` 的行；首轮回溯时只保留第 1 轮。

### 1.5 上下文拼装：8k 字符怎么分

| Section | 上限 | 说明 |
| --- | ---: | --- |
| `[视频]` | — | 时长 + 检索范围 |
| `[大纲]` | 800 | 仅定位，不可引用；全片回退时只给标题 |
| `[会话摘要]` | 500 | 仅理解，不可引用 |
| `[最近两轮]` | 1,200 | 仅理解，不可引用 |
| `[上一轮证据]` | 800 / 3 行 | **可引用**；与当前证据重复的行只出现一次 |
| `[本轮证据]` | 12 行 × 400 字 | **可引用** |
| `[问题]` | 500 | — |
| 总计 | **8,000 字符** | 硬上限 |

分配顺序：先扣掉视频/大纲/上一轮/本轮/问题，剩下的给「最近两轮」，再剩下的给摘要。这样证据永远优先于历史。

### 1.6 从 8k 字符到 token 预算（D0–D5）

| 阶段 | 做了什么 | 结果 |
| --- | --- | --- |
| D0 | `TokenEstimator` 观测：ASCII 4 字符/token，CJK 1 字符/token；记录 `contextTokens` | 60 题平均 2,739.7 字符 / 1,840.6 估算 token；57 道单调用无帧题实际 prompt 平均 1,579.3，估算误差 17.85% |
| D1 | 用 57 个样本校准 `promptTokens = 260 + 0.72 × contextTokens`；加 `ContextManifest`（利用率/section 字符） | 误差降到 0.99%；16k 预算下平均利用率 11.5% |
| D2 | L1：利用率 50%–70% 时，证据行文本 400→200 字符 | 保留全部 seq/行，压缩前后校验，不一致回滚 |
| D3 | L2：70%–83% 时，摘要 500→250、历史 1200→600 | 最近两轮和引用证据不变 |
| D4 | L3：≥85% 时进一步收紧证据/摘要/历史/大纲；83%–85% 死区；仍超再 hard pass | 50 轮 3000 token 压力测试降到 100% 以下 |
| D5 | 2500 token 预算做 60 题 on/off + 20/30/50 轮 live | 正确率 47→45（-3.3pp）、Faithful 50→49、token -7.6%；长会话 -6.3%/-6.6%/-6.9%，只触发 L1/L2 |

**结论**：没达到「token 降 ≥30% 且质量损失 ≤2pp」的目标，所以默认 `VT_QA_CONTEXT_L1=false`、预算 16,000，压缩只作 opt-in；L3 只保留在单测和合成压力场景。

---

## 2. 数据流转

| 数据 | 存储 | 生命周期 | 谁读 |
| --- | --- | --- | --- |
| 会话 | `qa_conversation(task_id, generation, summary, summary_through_turn, topic_start_turn)` | 随结果 30 天 | 会话列表/历史 |
| 消息 | `qa_message(conversation_id, turn_no, video_turn_no, role, content, citations)` | 同上 | 历史、记忆、摘要 |
| 摘要 | `qa_conversation.summary` | 同上 | ContextBuilder |
| Agent trace | `qa_agent_run(trace_json, message_id)` | 同上 | 前端「调查过程」 |
| 前端会话选择 | `sessionStorage`（按 task + generation） | 标签页 | AskPanel |

### 2.1 刷新恢复

- 页面把视频 ID 放地址，把选中的 `conversationId` 按 `task + generation` 存标签页。
- 刷新后：`GET /conversations` 列会话 → 选中 → `GET /conversations/{id}` 拉历史。
- 正在生成的回答按 `conversationId` 投递；切走再回来仍能看到。
- 切换文件/任务时取消旧请求、清定时器，避免「上一个视频的回答串到当前视频」。

### 2.2 并发与隔离

- 同一会话：`SELECT ... FOR UPDATE` 行锁，两个请求串行，`turn_no` 不会撞。
- 同一任务多会话：V9 允许 `default_session` 为 NULL 的多个显式会话，唯一键 `(task_id, generation, default_session)` 保证只有一个默认会话。
- 发布栅栏：回答前后各查一次 `published(task)`（`FOR SHARE`），解析被重新发布时返回 409「当前任务或解析版本与会话不匹配」。

---

## 3. 技术选型与思考

| 决策点 | 选择 | 备选 | 为什么 | 代价 |
| --- | --- | --- | --- | --- |
| 记忆载体 | MySQL | Redis、内存、向量库 | 可审计、可恢复、随结果过期；会话量小 | 每次问答几条 SQL |
| 摘要 | 抽取式 | LLM 生成式 | 零成本、不编、可测试 | 啰嗦、可能断章 |
| 历史窗口 | 最近 2 轮 | 全部、最近 10 轮 | 只用于指代，2 轮够；多了挤占证据 | 跨多轮的指代会丢 |
| 上一轮证据 | 按 seq 回表 | 存文本快照 | 证据可能被更新/过期；回表拿到权威内容 | 多一次查询 |
| 隔离键 | task + generation | task 单独 | 重新解析后旧会话不能引用旧证据 | 换版本 = 新会话 |
| 上下文上限 | 8k 字符 | 按 token 动态 | 简单、可预测；token 预算只做观测 | 中文 token 估算不精确 |
| 压缩 | L1–L3 阈值 | 固定截断 | 分级、保证据、可回滚 | 实测收益不足，默认关 |

### 3.1 为什么「上一轮证据」要回表重读

如果直接把上一轮回答的文本塞进 prompt，会有两个问题：① 文本里有模型自己的措辞，下一轮可能把「模型的解释」当成「视频事实」；② 引用序号会失效。

回表读 `parse_timeline` 的原始行，拿到的是**和本轮证据同构的对象**（seq、时间、来源、文本），可以继续被引用，也不会把模型的推断当成证据。

### 3.2 为什么摘要不可引用

摘要可能压缩掉限定词（「在某种情况下」）、合并两个观点、或者截断否定句。如果允许引用摘要，模型可以用一个「看起来有出处」的编号说错话。**把「理解用」和「引用用」的上下文分开，是这套记忆设计里最重要的边界。**

### 3.3 为什么 token 压缩默认关闭

D5 的实测：token 只降 7.6%，正确率掉 3.3pp，长会话也没到 L3。原因是当前 8k 字符上限本来就只有 ~1.8k token，16k 预算利用率 11.5%——**根本没有压缩的必要**。继续压只会损伤证据文本。这个「负结果」本身值得讲：不是所有优化都该上线。

---

## 4. 边界情况与失败处理

| 场景 | 系统行为 |
| --- | --- |
| 刷新页面 | 按 task+generation 恢复会话与消息；trace 一起回来 |
| 换解析代次 | `published` 失败 → 409；前端提示重新打开视频 |
| 结果过期（30 天） | 同 409/404；会话不可读 |
| 上一轮引用的行已过期/被清理 | `evidenceBySeq` 返回空 → 该层为空，不报错 |
| 摘要更新失败 | 只记 warn；下一轮 `due` 仍为 true，自动重试 |
| 摘要与消息不一致 | `saveSummary` 带 `summary_through_turn` 乐观锁，旧写不覆盖新写 |
| 同一会话并发提问 | 行锁串行；后到者看到前一轮的消息 |
| 两个标签页同一会话 | 串行；`turn_no` 唯一键兜底 |
| 多会话 | V9 允许；默认会话唯一 |
| 闲聊插在视频轮之间 | `video_turn_no` 独立编号，视频记忆不被打断 |
| 「未找到相关片段是啥意思」 | `QaNotice` 直接解释上一轮提示，不检索、不计视频轮 |
| 追问跨话题 | `topicStart` 限定记忆范围；`shiftsScope` 不拼上一问 |
| 首轮回溯 | `firstQuestion` + `forTopic(earliest=true)` 只取第 1 轮摘要 |
| 问题为空或超长 | 空/超过 500 字 → 400 Bad Request |
| 模型两次输出不合规 | 第二次直接 502，不无限重试 |
| 上下文超 8k | 按 section 预算截断；证据优先 |
| token 估算偏差 | 只用于观测/压缩触发，不用于硬截断（默认关） |

---

## 5. 面试可能问到的问题

### 5.1 基础

**Q1：为什么需要记忆？直接把历史全放进去不行吗？**
三个原因：① 长会话会超上下文；② 历史里的模型措辞会污染证据（模型把自己上一轮的解释当事实）；③ 成本随轮数线性涨。三层记忆是「按用途取最小集」：指代用最近两轮、追问用上一轮证据、远期用摘要。

**Q2：三层记忆分别解决什么问题？**
最近两轮解决指代（它/这两者）；上一轮证据解决「接着刚才的数字说」且仍可引用；摘要解决「我们前面聊过什么」的宏观回忆。三者都不可互相替代。

**Q3：为什么摘要用抽取式，不用 LLM？**
零成本、不会编、可单测。缺点是啰嗦、可能截断，但摘要只用于理解、不可引用，错误代价低。如果以后要提升长会话体验，可以换成 LLM 摘要 + 事实校验，但要先证明收益。

**Q4：会话为什么绑 generation？**
重新解析会发布新一代时间轴和证据，seq 的含义可能变。旧会话如果继续引用旧 seq，会指到错的片段。绑 generation 后，换代次就是新会话，物理隔离。

**Q5：刷新后怎么恢复？**
会话、消息、引用、trace 都在 MySQL；前端按 task+generation 记住选中的 conversationId，刷新后拉历史。正在生成的回答按 conversationId 投递，切回来还能看到。

### 5.2 深挖

**Q6：追问改写会不会把无关上下文带进来？**
会，所以有三道闸：`NEW_TOPIC` 直接不拼；`shiftsScope`（「从前面接到后面」）只搜当前问；`topicStart` 限定记忆范围。改写只影响检索词，不改变证据引用规则。

**Q7：`topicStart` 和 `turnNo` 有什么区别？**
`turnNo` 是会话内所有消息的轮次（含闲聊）；`videoTurnNo` 只数视频轮；`topicStart` 是「当前话题从第几个视频轮开始」。三者分开，才能在「闲聊插入」「话题切换」「首轮回溯」时都不乱。

**Q8：上一轮证据为什么要限制 3 条？**
上下文预算有限，且追问通常只围绕上一轮的 1–2 个关键证据。取全部引用会挤掉本轮证据；取 3 条覆盖大多数追问。

**Q9：摘要什么时候触发？为什么跳过最近 2 轮？**
`completed > 6 && completed - 2 - cursor >= 3`：太早摘要没意义，太频繁浪费；跳过最近 2 轮是因为它们已经在「最近两轮」层里，重复放会浪费预算。

**Q10：并发提问会怎样？**
会话行锁串行化；`(conversation_id, turn_no, role)` 唯一键兜底；两个请求不会拿到同一个 turn。代价是同一会话的第二个请求要等第一个完成。

**Q11：上下文 8k 字符怎么保证证据不被挤掉？**
先分配固定 section（视频/大纲/上一轮/本轮/问题），剩余才给历史和摘要。证据行有 12 行硬上限，每行 400 字符；超了先压历史和摘要，不压证据（除非开启 L1+ 压缩）。

**Q12：token 估算为什么是 260 + 0.72x？**
D0 用 57 道单调用、无帧的样本，把「估算上下文 token」和供应商返回的 `prompt_tokens` 做线性拟合。260 是系统提示和格式的固定开销，0.72 是中文实际 token/估算 token 的比例。只在同一模型/同一提示结构下有效，换模型要重校。

**Q13：L1–L3 压缩的阈值为什么是 50/70/85？**
分级触发：50% 开始轻度收紧行文本，70% 收紧历史和摘要，85% 全面收紧。83%–85% 设死区，避免在阈值附近反复横跳。所有级别都保留证据 seq/行，压缩后校验不一致就回滚。

**Q14：为什么压缩默认关闭？**
D5 实测 token 只降 7.6%、正确率 -3.3pp，没达到 30% 降本目标；当前 8k 字符远低于 16k token 预算（利用率 11.5%），压缩没有收益。**负结果也是结果，不该为了「有优化」而上线。**

### 5.3 反例与缺陷

**Q15：这套记忆最大的问题？**
① 摘要按话题过滤依赖 `topic_start_turn`，迁移数据和复杂话题切换可能不准；② 最近两轮对「跨三轮的指代」不够；③ 没有长期用户偏好记忆（也不需要）；④ 记忆质量没有独立评测，只有端到端 60 题。

**Q16：如果用户问「我们第一轮聊了什么」？**
`refersToFirstTurn` 命中 → 用 `firstQuestion` 作为上一问、`topicStart` 临时回到 1、摘要只取第 1 轮。如果第 1 轮已被摘要覆盖，能答；如果没有（轮次太少没触发摘要），只能靠消息表——当前 `firstQuestion` 只取问题，不取答案，这是一个已知限制。

**Q17：多用户/多租户要改什么？**
会话表加 `user_id`，所有查询带用户过滤；`media_file` 的秒传要加归属校验（否则 MD5 命中会拿到别人的 mediaId）；限流按用户维度；trace 访问控制。

### 5.4 系统设计延伸

**Q18：如何支持超长会话（100 轮）？**
① 摘要改成层次化（每 10 轮一级摘要）；② 记忆检索化：把历史问答也建向量索引，按当前问题召回相关历史，而不是只取最近两轮；③ 明确「会话归档」策略。当前实现只做到「滚动摘要 + 最近两轮」。

**Q19：如何评测记忆？**
构造多轮追问集（指代、跨轮、话题切换、首轮回溯），固定前几轮内容，只看最后一问的正确率和引用；对照「无记忆 / 最近两轮 / 三层」三组。仓库目前只有端到端 60 题，没有专门的记忆评测，这是一个空白。

**Q20：如果重做，会改什么？**
把「记忆」做成独立的检索通道：历史问答 + 证据都进索引，按相关性召回，而不是按「最近 N 轮」硬切；同时保留「最近两轮」作为指代兜底。这样长会话和话题跳跃都更稳。

---

## 6. 代码与证据索引

| 内容 | 位置 |
| --- | --- |
| 会话编排 | `server/src/main/java/com/videotrace/parse/ConversationService.java` |
| 会话存储 | `ConversationStore.java` |
| 摘要 | `ConversationSummary.java` |
| 上下文拼装 | `ContextBuilder.java` |
| token 估算/预算 | `TokenEstimator.java`、`ContextBudget.java`、`ContextManifest.java` |
| 压缩策略 | `ContextCompressionPolicy.java` |
| 追问/话题 | `QuestionResolver.java`、`RetrievalRoute.shiftsScope` |
| 闲聊分流 | `ChatIntent.java`、`QaNotice.java` |
| 迁移 | `V6`–`V9`、`V11` |
| 压缩评测 | `docs/context-memory-upgrade.md`、`docs/evidence/qa-benchmark-60/context-d1-calibration-2026-12-04.json` |
| 前端会话 | `client/src/AskPanel.jsx`、`AgentTrace.jsx` |
