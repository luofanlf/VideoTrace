# 05 有界 ReAct Agent 与调查过程 trace

> **电梯陈述（30 秒）**：固定三步 RAG 的失败大多不是排序错，而是「只查一次就作答」。我把在线编排换成有界 ReAct：模型每轮只能从 `search / read_range / read_chapter / read_frames` 四个只读工具里选一个，Java 负责白名单、参数校验、预算、重复调用检测、引用校验和 one-shot 回退。预算写死为 3 轮 Plan、3 次工具、2 张原帧、4 次模型调用、20 秒。每次运行的完整步骤落 `qa_agent_run`，前端以默认折叠的「调查过程」展示，刷新还能恢复。60 题 holdout 上正确率 +13.3pp，但 McNemar p≈0.125 未达显著、token 2.27–2.34 倍，所以它是 opt-in，不是默认。

对应简历条目：

> 有界 ReAct Agent 与 trace：实现 [ 检索、精读、读章节、看原帧 ] 四个只读工具，服务端统一限制调用轮数、工具次数、原帧数量和超时，支持参数/引用修复、重复调用恢复与普通问答回退；保存agent runtrace，前端以可折叠的“调查过程”展示。

---

## 1. 链路

```
POST /ask
  └─ ConversationService.ask
       ├─ 会话锁 + 意图分流 + 追问改写（见 06）
       ├─ AgentSettings.enabled() && pipeline==timeline ?
       │    ├─ agentRuns.start(...) → RUNNING
       │    ├─ AgentOrchestrator.ask(task, question, query, memory)
       │    │    └─ Run.execute()
       │    │         ├─ 初始化 AgentState（问题/最近对话/摘要/上一轮证据/预算）
       │    │         └─ loop():
       │    │              ├─ 预算/ deadline 检查
       │    │              ├─ startPlan() → 组装 state prompt → 模型调用
       │    │              ├─ parse(JSON)：action 与 final 二选一
       │    │              ├─ 非法 → 修复一次（repair prompt）
       │    │              ├─ final → 引用校验 → SUCCEEDED
       │    │              ├─ action → 工具查找/参数校验/去重/预算
       │    │              │    ├─ 工具执行 → TOOL step
       │    │              │    ├─ 证据合并 → OBSERVE step
       │    │              │    └─ 下一轮
       │    │              └─ 任何失败 → FALLBACK（带原因）
       │    ├─ agentRuns.finish(trace)（成功/回退都落库）
       │    └─ 成功 → 用 Agent 的答案与引用
       │         回退 → 走原 one-shot QaService
       └─ store.append 消息；agentRuns.linkMessage(messageId)
```

### 1.1 四个工具

| 工具 | 参数 | 服务端约束 | 返回 |
| --- | --- | --- | --- |
| `search` | `query`、`chapters`(≤2) 或 `scope:"all"` 二选一、`sources`、`topK`(1–8) | 不接受时间范围；章节号必须在当前视频内；混合检索 topK + 邻行，最多 12 行 | 证据行 + 覆盖区间 + 摘要 |
| `read_range` | `startSeconds`、`endSeconds`、`maxRows`(1–6)、`sources` | 越界自动裁剪；单次跨度 >600 s 截断；不接受章节参数 | 区间内抽样行 + 覆盖区间 |
| `read_chapter` | `chapterIndex`(0 起) | 不接受 query/时间；章节必须存在 | 标题/摘要/关键词，**不返回整章原文** |
| `read_frames` | `seqs`(1–2)、`reason` | 只从当前 task+generation 读；单张 ≤512 KiB；最多 2 张 | JPEG + 对应 `EvidenceRef` |

**四个工具都是只读的**：没有写库、没有改状态、没有网络请求（除了读 MinIO 的帧）。这是「模型可以决定查什么，但不能决定改什么」的边界。

### 1.2 预算表（`AgentBudget.Limits`）

| 预算 | 默认值 | 超限行为 |
| --- | ---: | --- |
| Plan 轮数 | 3 | FALLBACK「Plan 轮数已用尽」 |
| 工具调用 | 3 | FALLBACK「工具调用预算已用尽」 |
| 原帧 | 2 | FALLBACK「原帧预算已用尽」 |
| 模型调用 | 4（= 轮数 + 1，留给修复） | FALLBACK「模型调用预算已用尽」 |
| 证据行 | 12 | 按策略合并，不报错 |
| 上下文 | 8,000 字符 | prompt 截断 |
| 答案 | 2,000 字符 | 解析失败 → 修复 |
| deadline | 20 s | FALLBACK「超过单题 deadline」 |

### 1.3 循环的关键代码

```java
while (true) {
    if (budget.deadlineExceeded()) return fallback("超过单题 deadline");
    if (pending == null) {
        if (!budget.startPlan()) return fallback("Plan 轮数已用尽");
        lastAttempt = attempt(prompt, frames);
        if (lastAttempt.error() != null) {
            if (!canRepair()) return fallback(...);
            lastAttempt = repair(lastAttempt, lastAttempt.error());
            if (lastAttempt.error() != null) return fallback(...);
        }
        pending = lastAttempt.decision;
    }
    if (decision.finalAnswer != null) return finish(decision);   // 校验引用
    var tool = tools.find(action.tool).orElse(null);
    if (tool == null) { /* 修复一次或回退 */ }
    if (signatures.contains(signature)) { /* 第一次提示，第二次回退 */ }
    if (!budget.canCallTool()) return fallback(...);
    result = tool.execute(call);                                  // 参数错误 → 修复一次
    budget.takeToolCall();
    if (!result.frames().isEmpty()) budget.takeFrames(result.frames().size());
    state = state.withEvidence(result.evidence()).withCoverage(result.coverage());
    pendingFrames = result.frames();
}
```

**注意顺序**：去重检查在扣工具预算之前——重复调用不应消耗预算，否则模型可以靠重复把额度耗光。

### 1.4 证据账本：不是简单追加

`AgentState.withEvidence` 在超过 12 行时按固定策略保留：

1. 旧证据按 seq 排序，保留前 4 行（保证最初的发现不丢）。
2. 新工具返回的、旧账本里没有的行，保留前 3 行。
3. 保留新结果的最后 1 行（往往是补充的关键）。
4. 剩余名额按 seq 做**时间分层抽样**填满。

这个策略来自一个真实失败：Q14 第一版只保留「最早 12 行」，第二轮补查解码器/Add & Norm 时新行全被丢掉，答案缺一个要点。改成上面的策略后，后续检索的行不会再被整体丢弃。

### 1.5 引用校验：三层

```java
// 1) 正文 [#n] 与 citations 数组必须完全一致（集合相等）
if (!inline.equals(cited)) throw new InvalidPlan("正文 [#n] 与 citations 不一致");

// 2) 每个 cited seq 必须在 state.evidence 里真实出现过
var missing = cited.stream().filter(seq -> !evidence.containsKey(seq)).toList();
if (!missing.isEmpty()) throw new InvalidPlan("citations 包含尚未返回的行号");

// 3) 没有引用 → 不编答案
String answer = citations.isEmpty() ? "现有材料不足以回答。" : finalAnswer.answer;
```

第三层很重要：模型可以返回「没有证据」的空 citations，但这时答案会被服务端替换成标准提示，**不允许「无引用的事实陈述」通过**。

### 1.6 回退语义

| 触发 | trace 状态 | 用户看到 |
| --- | --- | --- |
| deadline / 预算耗尽 / 重复两次 / 参数修复失败 / 模型不可用 | `FALLBACK` | one-shot 的答案，附「调查过程 · 已回退」 |
| 正常完成 | `SUCCEEDED` | Agent 答案 + 完整步骤 |
| 进程异常（未捕获） | `FAILED` | one-shot 答案；trace 只有状态 |

回退不是「失败」：`ConversationService` 在 `outcome.succeeded()` 为 false 时直接调 `qa.ask(...)`，用户总能拿到答案。**Agent 是增强路径，不是唯一路径。**

---

## 2. 数据流转

### 2.1 一轮的 prompt 结构

```
[目标] 问题 + 检索改写参考
[预算] 剩余轮数 / 工具 / 原帧 / 时间；最后一轮会明确说「不要调工具」
[已看区间] 合并后的 coverage（最多显示 8 段）
[最近观察] 上一条 OBSERVE 的摘要（≤500 字符）
[未决问题] openQuestions（最多 5 条）
[已获证据] [#seq] [start,end) 来源：文本（受 maxContextChars 约束）
[本轮画面] 图 1 对应 [#4 00:02:19]（仅 read_frames 后的一轮）
[下一步] 策略提示
```

### 2.2 trace 的结构

```json
{
  "status": "SUCCEEDED",
  "iterations": 2,
  "toolCalls": 1,
  "elapsedMs": 3103,
  "steps": [
    {"index":0,"type":"PLAN","tool":"","args":{},"summary":"先检索 batch norm",
     "promptTokens":1180,"completionTokens":96,"elapsedMs":880},
    {"index":1,"type":"TOOL","tool":"search","args":{"query":"batch norm"},"summary":"命中 6 行（#12、#13…）","elapsedMs":45},
    {"index":2,"type":"OBSERVE","tool":"","args":{},"summary":"命中 6 行；累计证据 6 行，覆盖 1 段","elapsedMs":0},
    {"index":3,"type":"PLAN","tool":"","args":{},"summary":"证据已足够",
     "promptTokens":1420,"completionTokens":88,"elapsedMs":1010},
    {"index":4,"type":"FINAL","tool":"","args":{},"summary":"回答完成","elapsedMs":0}
  ]
}
```

- 存 `qa_agent_run.trace_json`，`message_id` 在回答消息落库后回填。
- **不存 JPEG**：只存 `seq/time/frameIndex`，避免表膨胀和隐私问题。
- 前端 `AgentTrace.jsx` 用原生 `<button aria-expanded>` 默认折叠，展开后按步骤渲染，能从摘要里的时间区间跳转到证据行。

### 2.3 一次 Agent 运行的成本

| 项 | 典型值（60 题） | 说明 |
| --- | ---: | --- |
| 平均轮数 | 2.13（B）/ 2.17（C） | 大多数题 2 轮 |
| 平均工具 | 1.13 / 1.17 | 多数只调一次 search |
| 延迟 | 2.84–2.94 s 平均，5.4 s p95 | one-shot 1.10 s |
| token | 2.27–2.34 倍 | 主要是多轮 prompt 重复带证据 |

---

## 3. 技术选型与思考

| 决策点 | 选择 | 备选 | 为什么 | 代价 |
| --- | --- | --- | --- | --- |
| 编排 | 自研有界 ReAct | Spring AI Tool Calling、LangChain4j | 预算/白名单/引用校验/trace 都要精确控制；框架的循环是黑盒 | 代码量大，工具 schema 要手写 |
| 每轮动作数 | 1 个工具或 final | 并行多工具 | 预算可数、trace 清晰、失败半径小 | 多工具场景多一轮 |
| 工具集 | 4 个只读 | 开放 SQL/任意检索 | 安全、可校验、可预算 | 表达能力受限 |
| 原帧 | 最多 2 张，只进下一轮 Plan | 自由多模态循环 | 防止无限看图、控制 token 与隐私 | 复杂视觉题不够 |
| 修复 | 全局最多 1 次 | 每步修复 | 防「修复死循环」把预算耗光 | 第二次错误直接回退 |
| 回退 | one-shot | 直接报错 | 用户始终有答案 | 回退时成本翻倍（Agent 已花的 token + one-shot） |
| 观测 | MySQL trace + 前端折叠 | 日志、LangSmith | 无外部依赖、可回放、可评测 | 没有分布式 tracing |

### 3.1 为什么「有界」比「更强」重要

无界 ReAct 的典型故障：模型反复调同一个工具、把上下文撑爆、一次问题花掉几十次调用。线上无法接受「成本随模型心情波动」。

有界的三层：
1. **轮数/工具/帧/模型调用**都是硬上限，超了立刻回退。
2. **参数**由服务端校验（章节号、时间范围、topK、seq 数），模型不能传任意 SQL/路径。
3. **证据**只能来自工具返回，引用只能引用账本里的 seq。

### 3.2 为什么 `read_chapter` 不返回原文

一章可能 120 秒、几十行，直接返回会挤爆 8k 上下文，而且模型会偷懒「读一章就答」。只给标题/摘要/关键词，逼它用 `read_range` 精确取原文——**工具设计要引导模型走「先定位、再精读」的路径**。

### 3.3 为什么重复调用要「先提示、再回退」

模型重复调用通常是因为「它以为上次没成功」或「章节编号 0/1 混淆」。第一次重复插入一条 OBSERVE：「重复调用已忽略，结果与上次相同，请换参数或直接回答」，给模型一次自我纠正的机会；第二次仍重复才回退。`read_chapter` 的输出同时标注「第 N 章」和 `chapterIndex=0`，就是为这个失败模式加的。

### 3.4 为什么用虚拟线程调模型

`future.get(remainingMillis)` 需要一个可中断的等待；虚拟线程 + `cancel(true)` 能在 deadline 到点时立刻放弃，不把 HTTP 请求拖过单题预算。平台线程池也可以，但会占住 4 个线程里的一个；虚拟线程更轻。

---

## 4. 边界情况与失败处理

| 场景 | 系统行为 |
| --- | --- |
| 模型输出 markdown 代码块 / 前后有解释 | `cleanJson` 去掉 Markdown 围栏和首尾杂讯；仍非法才修复 |
| `action` 与 `final` 同时出现/都没有 | 非法 → 修复一次 |
| 未知工具名 | 修复一次（提示可用工具），再错回退 |
| 工具参数类型错/越界 | 工具抛 `IllegalArgumentException` → 带错误信息修复一次 |
| `search` 传时间范围 | 明确报错「请用 read_range」，修复 |
| `chapters` 超过 2 / 章节越界 | 参数错误 → 修复 |
| `read_frames` 超过 2 张 | 预算预检直接回退（不执行） |
| 重复调用第一次 | 插入 OBSERVE，继续下一轮（不扣工具预算） |
| 重复调用第二次 | 回退 |
| 模型返回空/超时/HTTP 5xx | `ModelFailure` → 回退 |
| 引用正文与数组不一致 | `InvalidPlan` → 修复一次；再错回退 |
| 引用不存在的 seq | 同上 |
| 没有引用 | 答案替换为「现有材料不足以回答」 |
| 最后一轮还想调工具 | prompt 明确要求返回 final；若仍调工具，预算拒绝 → 回退 |
| 预算在工具执行中途耗尽 | deadline 只在轮次边界检查；工具本身有界（topK/区间/2 张） |
| trace 落库失败 | 只记 warn，不影响答案；历史里没有 trace |
| Agent 总开关关闭 | 不创建 run，不返回 `agent` 字段，行为与旧版一致 |
| `VT_QA_AGENT_FRAMES=false` | 注册表不注册 `read_frames`，prompt 里也没有 |

---

## 5. 评测：Agent 到底值不值

### 5.1 A/B/C 设计

| 组 | 系统 |
| --- | --- |
| A | one-shot RAG（`/ask-single`） |
| B | 有界 ReAct，禁用 `read_frames` |
| C | 有界 ReAct，启用 `read_frames` |

同一 task 155、同一冻结时间轴、同一模型（`deepseek-flash`）、同一批题。

### 5.2 结果

| 指标 | A | B | C |
| --- | ---: | ---: | ---: |
| holdout 30 严格正确 | 24/30 (80.0%) | **28/30 (93.3%)** | 27/30 (90.0%) |
| 全部 60 严格正确 | 45/60 (75.0%) | **53/60 (88.3%)** | 52/60 (86.7%) |
| holdout Faithful | 24/30 | **28/30** | **28/30** |
| 全部 60 Faithful | 51/60 | 55/60 | **57/60** |
| holdout 引用有效 | 30/30 | 30/30 | 30/30 |
| fallback（60 题） | 0 | 2/60 | 2/60 |
| token（60 题） | 102,595 | 232,536（2.27×） | 239,684（2.34×） |
| 平均延迟（60 题） | 1.10 s | 2.84 s | 2.94 s |

配对检验：holdout A→B +13.3pp，bootstrap 95% CI [+3.3, +26.7]，但 McNemar p≈0.125。两个口径不一致（CI 下界为正、p 却不显著），我按更保守的 McNemar 口径说「未达显著」。全部 60 题 p≈0.039，但包含 dev，不能当干净泛化。

### 5.3 怎么读

- **收益集中在单跳/时序/因果**：single_hop 27→33，temporal 5→7，causal 3→5（60 题口径）。
- **跨章和全局没赢**：C 跨章 1/2（A/B 2/2），B/C 全局 0/2（A 1/2）。3 轮/12 行预算对「要串三块证据」的题偏紧。
- **Q14 是典型**：Agent 覆盖了输入/目标和编码器/解码器，但 Add & Norm 的 #60 没进最终证据。这不是排序问题，是预算问题。
- **结论**：Agent 是 opt-in，不是默认。**面试时主动说「没到统计显著、成本超 2 倍」，比吹「Agent 大幅提升」可信得多。**

---

## 6. 面试可能问到的问题

### 6.1 基础

**Q1：为什么不用 Spring AI 的 Tool Calling？**
Spring AI 的工具调用是「模型给参数 → 框架执行 → 结果回填」的循环，但预算、白名单、引用校验、重复检测、trace 都要自己加；而它的循环边界不透明，很难在「第 3 次工具后强制 final」。自研一个 300 行的循环，换来完全可控的成本和可测试性。模型接入仍然用 Spring AI（`ChatClient` + 多模态），只是编排自己写。

**Q2：ReAct 和普通 RAG 的区别？**
RAG 是「检索一次 → 生成」；ReAct 是「想 → 做 → 看 → 再想」。区别不在模型，在**是否允许根据中间结果改变下一步**。多跳题（「A 和 B 的分工，以及 C 在哪一步」）需要先找到 A，再根据 A 的上下文找 B。

**Q3：为什么是四个工具，不是更多？**
每个工具都要有清晰的「什么时候用」和「参数约束」。四个覆盖了：按主题找（search）、按时间读（read_range）、先看结构（read_chapter）、看画面（read_frames）。加工具会增加模型选错的概率和 prompt 长度，收益不明显。

**Q4：预算为什么是 3 轮/3 工具？**
60 题里平均 2.13 轮、1.13 次工具，3 轮覆盖绝大多数；再大 token 线性涨，而跨章题仍不一定解决。这是「成本上限」而不是「效果最优」。

**Q5：Agent 失败后用户看到什么？**
one-shot 的答案，加上「调查过程 · 已回退」。用户不会看到错误页；trace 里能看到回退原因，便于排查。

### 6.2 深挖

**Q6：怎么防止模型引用不存在的证据？**
三道：工具返回的 `EvidenceRef` 是唯一可引用集合；final 的 citations 必须都在 `state.evidence` 里；正文 `[#n]` 必须和 citations 集合完全相等。任何一条不满足 → 修复一次 → 再错回退。

**Q7：模型重复调用同一个工具怎么办？**
按 `tool + 排序后的 args` 生成签名。第一次重复：不执行、不扣预算，插入 OBSERVE 提示「结果与上次相同，请换参数或直接回答」；第二次重复或没有剩余轮数：回退。这是「恢复一次」而不是「立刻失败」。

**Q8：参数修复会不会变成无限循环？**
不会。`repaired` 是全局标志，一次问题最多修复一次；修复后仍非法直接回退。模型调用预算也只有 4 次（3 轮 + 1 修复）。

**Q9：证据账本为什么不是 FIFO/LRU？**
因为「旧证据」和「新证据」都可能关键：旧的是已确认的发现，新的是补充。固定保留「旧前 4 + 新前 3 + 新最后 1」，剩下按时间分层抽样，兼顾时间覆盖和先后顺序。

**Q10：`read_frames` 的图片会不会进 trace/日志？**
不会。trace 只存 `seq/time/frameIndex` 元数据；图片只进入紧接着的那次 Plan 调用，不落库。这样既控制表大小，也避免把视频画面写进日志。

**Q11：多模态轮次怎么控制？**
`read_frames` 最多 2 张，且只在下一轮 Plan 使用；下一轮结束后 `pendingFrames` 清空。图片不能被「无限重看」，也不会跨轮累积 token。

**Q12：Agent 和 one-shot 的引用语义一致吗？**
一致：都要求正文 `[#n]` 与 citations 数组完全对应，都从 DB 证据对象填时间。区别是 Agent 的证据来自多轮工具，one-shot 来自一次检索。

**Q13：超时是怎么实现的？**
`AgentBudget` 记录 deadline；每轮开始检查；模型调用放在虚拟线程，`future.get(remainingMillis)`，超时 `cancel(true)` 并抛 `ModelFailure`。工具本身有界（topK/区间/2 张），不需要单独超时。

**Q14：如果模型一直返回「证据不足」怎么办？**
prompt 明确写「不要因为『现有材料不足以回答』提前结束；gaps 非空时优先继续调查」。如果它仍提前 final，且 citations 为空，答案会被替换成标准提示——这是产品可接受的「诚实失败」。

### 6.3 反例与缺陷

**Q15：Agent 最大的问题是什么？**
成本 2.3 倍、延迟 2.6 倍，收益在统计上不显著，跨章/全局还是短板。**它现在是一个「值得保留的实验特性」，不是「默认能力」。** 如果面试官问「为什么上线」，答：「默认关闭，按需开启；上线的是可控的编排骨架，不是『Agent 一定更好』的结论。」

**Q16：为什么跨章题没赢？**
3 轮 / 12 行证据对「三块证据 + 比较」不够。可能的解法：① 先让模型列子问题（planning），再按子问题分配预算；② 提高证据行数但压缩每行字符；③ 章节级摘要索引，先读摘要再精读。这些都没做，是下一步。

**Q17：回退会不会让成本更高？**
会。回退意味着 Agent 已经花掉的 token 白花，再跑一次 one-shot。60 题里 fallback 只有 2/60（3.3%），所以整体可接受；如果 fallback 率上升，要优先修 Agent 而不是加大预算。

**Q18：trace 有什么隐私风险？**
trace 存问题、计划摘要、工具参数、证据行号，不存原帧和完整证据文本（证据文本在 `parse_timeline` 里，受 30 天保留期约束）。单用户本地场景风险低；多租户要加访问控制。

### 6.4 系统设计延伸

**Q19：如何让 Agent 支持跨视频？**
工具要加「视频选择」维度（`videoId` 参数或先做视频级检索），预算要跨视频分配，trace 要记录跨视频证据。当前所有工具都用 `taskId + generation` 锁定单视频，这是有意的安全边界。

**Q20：如何评估一个新工具值不值得加？**
固定题单 + A/B：加工具前后比正确率、token、fallback 率；如果只提升 1–2 题但 token +30%，不加。`read_frames` 的评估就是例子：Q16 能读到颜色，但 one-shot 也会抓 1 张帧，所以「链路可用」不等于「Agent 更好」。

---

## 7. 代码与证据索引

| 内容 | 位置 |
| --- | --- |
| 编排循环 | `server/src/main/java/com/videotrace/parse/agent/AgentOrchestrator.java` |
| 预算 | `AgentBudget.java`、`AgentSettings.java` |
| 工具 | `agent/tools/SearchTool.java`、`ReadRangeTool.java`、`ReadChapterTool.java`、`ReadFramesTool.java` |
| 工具注册 | `AgentToolRegistry.java` |
| 状态与证据账本 | `AgentState.java`、`EvidenceRef.java` |
| prompt | `AgentPrompt.java` |
| 知识适配 | `AgentKnowledgeAdapter.java` |
| trace 落库 | `AgentRunStore.java`、`V11__qa_agent_run.sql` |
| 前端折叠 | `client/src/AgentTrace.jsx` |
| 单测 | `AgentOrchestratorTest.java`、`AgentToolsTest.java`、`AgentBudgetTest.java`、`AgentStateTest.java` |
| 十题对照 | `docs/evidence/agent-mvp/report.md` |
| 30 题 | `docs/evidence/qa-benchmark-30/report.md` |
| 60 题 | `docs/evidence/qa-benchmark-60/report.md` |
