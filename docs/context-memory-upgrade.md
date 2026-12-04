# VideoTrace 上下文与记忆管理升级

> 日期：2026-12-04
> 状态：D0–D5 已完成 2026-12-05；压缩默认关闭
> 目标：把当前“固定字符预算 + 分层上下文”升级为“token 预算 + 证据安全的分级压缩”，并在长会话中控制 token、成本与引用漂移。
> 非目标：跨视频记忆、用户画像、向量长期记忆、扩大模型上下文窗口本身。

## 0. 一句话结论

当前实现解决的是“多轮追问不丢事实”，下一阶段要解决的是“长会话、工具结果变大后，上下文不无界膨胀，同时不丢引用”。

升级不直接等于“把预算调到 128k”。128k 只是模型窗口上限示例；如果输入预算直接放大，成本和延迟也会放大。正确顺序是：

1. 先量清楚 token 与利用率；
2. 再把字符预算换成 token 预算；
3. 再做证据安全的 L1/L2/L3 压缩；
4. 最后用长会话和 60 题回归决定是否默认开启。

## 1. 当前基线

### 1.1 已实现

- 会话绑定 `taskId + generation`，刷新恢复最近 50 条消息；
- 模型近期对话窗口通常保留最近两轮；
- 上一轮引用证据按 `seq` 回 MySQL 重读，最多 3 行；
- 超过 6 轮后生成抽取式摘要，最多 500 字，不额外调用模型；
- `ContextBuilder` 按字符预算装配：大纲、摘要、最近对话、上一轮证据、本轮证据；
- Agent 证据账本最多 12 行，工具返回先写 `AgentState`，最终引用只能引用状态里的行；
- 13 轮长对话可回溯首轮事实；60 题 A/B/C 和检索-only 已跑完。

### 1.2 当前缺口

| 缺口 | 影响 |
| --- | --- |
| 预算按字符，不按模型 tokenizer | 中英文/JSON/代码的 token 密度不同，预算不准 |
| 没有上下文利用率指标 | 不知道什么时候该压，压多少 |
| 摘要按轮数触发，不按压力触发 | 长工具结果可能先把上下文撑大，摘要还没触发 |
| 工具结果只有固定上限 | 不能根据当前压力动态收紧 |
| 没有压缩前后的引用保护与回滚 | 压缩可能丢已引用行，造成引用漂移 |
| 没有长会话 token/成本曲线 | 无法证明升级收益 |
| 没有压缩事件可观测 | 出问题只能看最终 prompt，难以定位 |

## 2. 目标架构

```text
ConversationService
  → ContextAssembler           # 收集 section，不直接拼字符串
  → TokenBudget                # 模型窗口、输出预留、输入预算
  → CompressionPolicy          # 利用率、阈值、滞回
  → ContextCompressor          # L1/L2/L3
  → CitationGuard              # 已引用证据不可丢
  → ContextManifest            # 每段 token/chars、压缩级别、被丢弃项
  → QaService / AgentOrchestrator
```

### 2.1 上下文 section

| section | 是否可压缩 | 说明 |
| --- | --- | --- |
| system / 任务约束 | 否 | 固定，最后才动 |
| 当前问题 | 否 | 不可截断 |
| 本轮证据 | 部分 | 未引用可压，已引用不可丢 |
| 上一轮证据 | 部分 | 已引用不可丢，最多 3 行 |
| 最近两轮对话 | 否 | 指代和追问需要 |
| 更早对话 | 是 | 优先摘要 |
| 滚动摘要 | 是 | 可再压缩 |
| 大纲 | 是 | 全局定位需要，但可缩短 |
| 旧工具观察 | 是 | 最先压 |

### 2.2 预算定义

不要写死 128k。使用：

```text
maxInputTokens = modelContextWindow
               - maxOutputTokens
               - safetyMargin
               - imageTokenBudget
```

配置示例：

```properties
videotrace.qa.context.max-input-tokens=16000
videotrace.qa.context.l1-threshold=0.50
videotrace.qa.context.l2-threshold=0.70
videotrace.qa.context.l3-threshold=0.85
videotrace.qa.context.low-watermark=0.60
videotrace.qa.context.compression-enabled=false
```

说明：

- `16000` 是 MVP 起点，不是最终值；等 D0 量完再调；
- 如果模型窗口只有 64k/128k，输入预算也必须给输出和图片留空间；
- 阈值是“可用输入预算”的比例，不是模型总窗口；
- 所有阈值可配置，便于回归和 A/B。

### 2.3 三级压缩

| 级别 | 触发 | 动作 | 不做什么 |
| --- | --- | --- | --- |
| L0 | < 50% | 不压缩 | — |
| L1 | 50%–70% | 收紧旧工具结果、未引用证据、过大章节摘要 | 不摘要整段对话，不动最近两轮 |
| L2 | 70%–85% | 滑动窗口 + 旧对话摘要；保留最近两轮和全部已引用证据 | 不丢当前问题/当前引用 |
| L3 | ≥ 85% | auto-compact：收紧证据/摘要/历史/大纲文本，超预算再做 hard pass | 不丢 seq/证据行；异常回滚 |

补充规则：

- **滞回**：D4 先用 83%–85% 死区避免边界抖动；跨轮低水位需要持久化压缩状态，D5 再评估。
- **引用保护**：`protectedSeqs = 本轮 citations ∪ 上一轮 citations ∪ 当前工具刚返回的证据`。保护集超出预算时，不是硬丢，而是标记失败并走 fallback/提示。
- **确定性**：同一输入、同一预算、同一阈值，压缩结果必须可复现；不引入随机摘要。
- **摘要默认抽取式**：先用现有 `ConversationSummary`；LLM 摘要作为 D6 可选实验，不在 MVP 内默认开启。

## 3. 关键组件

### 3.1 TokenEstimator

```java
interface TokenEstimator {
    int estimate(String text);
    int estimate(List<ContextSection> sections);
}
```

- MVP：保守字符/token 比例 + 按 section 估算；
- 校准：用模型返回的 `usage.prompt_tokens` 对比估算值，记录误差；
- 不在服务端引入重量级 tokenizer 依赖，除非 D0 证明误差不可接受；
- 估算误差目标：±15% 以内；超过则调整比例或引入模型 tokenizer。

### 3.2 ContextManifest

```java
record ContextManifest(
    int estimatedTokens,
    int actualPromptTokens,      // 调用后回填
    double utilization,
    CompressionLevel level,
    int protectedRows,
    int droppedSections,
    List<SectionStat> sections
) {}
```

- 写入 agent trace 或现有运行记录，前端可忽略；
- 日志只打 section 摘要，不打完整 prompt；
- 为长会话评测提供逐轮 token 曲线。

### 3.3 CitationGuard

压缩前、压缩后各校验一次：

1. 所有 `protectedSeqs` 仍在可见证据中；
2. 每条正文 `[#n]` 都能在最终 `citations` 中找到；
3. `citations` 的 seq 必须真实存在于本轮可见证据；
4. 任一失败：放弃本次压缩，使用压缩前上下文；仍失败则 fallback。

### 3.4 CompressionPolicy

```java
record CompressionDecision(
    CompressionLevel level,
    List<String> actions,
    boolean compacted,
    String reason
) {}
```

- 只依赖 `utilization`、`protectedRows`、`lastCompactionTurn`；
- 有 83%–85% 死区；跨轮最小间隔留到 D5。
- 所有决策写入 manifest，便于复现。

## 4. 迭代计划

每个迭代都必须：**代码 + 单测/集成测试 + 文档更新 + 一次 push**。
每次 push 前跑完该迭代的验收命令；失败不 push，或 revert 后重新提交。

### D0：观测与基线（0.5–1 天）

**目标：** 不改行为，先量出 token、利用率和长会话曲线。

- 新增 `TokenEstimator`、`ContextStats` 扩展（estimated tokens、utilization、section 统计）；
- 在现有 `ContextBuilder` 输出上只读记录，不改变拼装结果；
- 增加 20 轮、30 轮长会话脚本/测试；
- 记录 60 题当前上下文字符/token 基线。

**验收：**

- 后端 268 项测试通过；
- 20/30 轮会话能输出逐轮 estimated tokens；
- 与 API `usage.prompt_tokens` 对比，记录误差；
- 60 题答案与引用不变。

**结果（2026-12-04）：**

- 60 题 A 组 one-shot 基线：上下文字符平均 **2739.7**、p95 **3223**；`TokenEstimator` 估算平均 **1840.6** token、p95 **2081**、最大 **2095**。
- 仅统计单次模型调用且无原帧的 57 题，实际 prompt 平均 **1667.5**、p95 **1784**，估算平均误差 **17.85%**；视觉题/二次调用题单独排除，不把多调用或图片 token 混入估算误差。
- 以 16k 试点预算计算，平均利用率 **11.5%**、p95 **13.0%**；说明当前固定的 8k 字符预算远低于 16k token 上限，D1 不能简单把预算放大到 128k。
- 30 轮合成会话测试确认 `ContextStats.estimatedTokens` 可输出，且上下文仍受 8k 字符上限约束。
- 产物：[60 题 context baseline](evidence/qa-benchmark-60/context-baseline-d0-2026-12-04.json) · [基线脚本](../../scripts/context-baseline.py)。

**Push：** `feat(context): 增加 token 与利用率观测`

### D1：Token 预算与 section manifest（1 天）

**目标：** 从字符预算切换到 token 预算，但仍不压缩。

- `ContextBudget`：模型窗口、输出预留、safety margin；
- `ContextAssembler`：section 化，输出 `ContextManifest`；
- `ContextBuilder` 使用 token 预算，保留字符预算作为兜底；
- feature flag 默认关闭，shadow 模式记录。

**验收：**

- 同一输入，估算 token 与 API 实测误差 ≤15%（D0 单调用无帧基线为 17.85%，D1 需校准）；
- 60 题答案/引用不变；
- 关闭 flag 时行为与当前完全一致；
- 新增 section 单测。

**结果（2026-12-04）：**

- `TokenEstimator.estimatePrompt` 采用 D0 57 个单调用无帧样本拟合的校准：`estimatedPromptTokens = 260 + 0.72 × estimatedContextTokens`。
- 校准后在 D0 样本上的平均绝对误差 **0.99%**、中位数 **0.77%**、最大 **3.4%**；估算 prompt 平均 **1584.8**，实际 **1579.3**。
- 新增 `ContextBudget`（shadow 默认 16000 input token）和 `ContextManifest`：记录 chars、context/prompt token、利用率、section 字符、当前压缩级别 `NONE`。
- D1 只计算 manifest，不改变上下文拼装、截断或答案；压缩 flag 到 D2 才接入。
- 校准只来自 task 155 的 57 个样本，D5 必须用长会话/新视频重新校准。
- 产物：[D1 calibration JSON](evidence/qa-benchmark-60/context-d1-calibration-2026-12-04.json)。
- 后端 **269 项**通过。

**Push：** `feat(context): 引入 token 预算与 manifest`

### D2：L1 证据安全压缩（1–2 天）

**目标：** 50%–70% 时只压旧工具结果/未引用证据，不动最近两轮和已引用行。

- 工具结果按 section 限额（行数/字符/token）；
- 旧观察只保留摘要 + seq，不保留全文；
- `CitationGuard` 接入；
- 压缩前后对比单测。

**验收：**

- 引用有效率 100%；
- 60 题正确率不下降超过 1 题；
- 长会话 L1 触发时 token 下降 ≥10%；
- 压缩失败自动使用原上下文，不报错。

**结果（2026-12-04）：**

- L1 在 50%–70% 利用率区间触发，只把**当前证据行文本**从 400 字符收紧到 200 字符；上一轮证据、最近两轮、问题和所有 seq 均保留。
- 压缩前后强制校验 `visibleSeqs` 与 `evidenceRows` 完全一致；任一不一致或利用率没有下降，就回滚到正常上下文，不返回半压缩结果。
- 新增 `VT_QA_CONTEXT_L1`，默认 `false`；当前 60 题上下文利用率约 10%，不会触发 L1，因此 60 题答案路径不变。
- 单测用 7000 token 预算进入 50%–70% 区间，验证 L1 后文本变短、12 个 seq 全保留、`level=L1`；低利用率仍为 `NONE`。
- 后端 **270 项**通过。

**Push：** `feat(context): 增加 L1 工具结果压缩`

### D3：L2 滑动窗口与摘要（1–2 天）

**目标：** 70%–85% 时压缩旧对话，保留最近两轮 + 全部引用证据。

- 复用现有 `ConversationSummary`，先抽取式；
- 旧对话进入摘要，最近两轮独立保留；
- 摘要触发从“纯轮数”扩展为“轮数或利用率”；
- 记录摘要 token 和压缩比。

**验收：**

- 30 轮长会话可回溯首轮事实；
- 引用无丢失；
- 最近两轮始终完整；
- 摘要不额外调用模型（MVP）。

**结果（2026-12-04）：**

- L2 在 **70%–85%** 区间触发，复用现有最近两轮（4 条消息）窗口；摘要上限 **500→250** 字符，窗口内历史预算 **1200→600**，当前证据行同时按 L1 收紧到 200 字符。
- 最近两轮消息、当前问题、所有 `visibleSeqs` 和 `evidenceRows` 继续保留；摘要/历史本来不可引用，因此引用集合不变。
- 压缩前后继续校验 `visibleSeqs`/`evidenceRows`；不一致或利用率未下降就回滚。
- 30 轮合成长会话验证：首轮事实保留在摘要前缀、第 58 轮仍进入最近窗口、12 个证据 seq 全保留，`level=L2`。
- `VT_QA_CONTEXT_L1` 作为 L1/L2 的总开关，默认 `false`；当前 60 题利用率约 10%，不会触发。
- 后端 **271 项**通过。

**Push：** `feat(context): 增加 L2 窗口与摘要压缩`

### D4：L3 auto-compact 与回滚（1–2 天）

**目标：** >85% 时自动 compact，压不下可回滚/降级。

- `CompressionPolicy` 增加 L3 和 83%–85% 死区；
- 全量 compact：旧观察归档、摘要重写、非保护 section 收缩；
- 压缩后二次校验；失败回滚到压缩前；
- 记录 `compact` step 到 trace。

**验收：**

- 50 轮压力测试不超预算；
- 不丢引用；压不下时 fallback 可解释；
- 85% 附近不抖动（滞回测试）；
- 60 题回归通过。

**结果（2026-12-04）：**

- L3 在 **≥85%** 触发；L2 上限收在 **83%**，83%–85% 留作死区，避免在阈值附近来回切换。
- L3 进一步收紧：当前证据行 200→120、历史 600→300、摘要 250→120、大纲 800→400、上一轮证据文本 400→200 字符。
- 若 L3 后仍超过 100% 预算，再做一层 hard pass（行 80、历史 160、摘要 80、大纲 200、上一轮 120）；仍不丢证据行，只压文本。
- 压缩前后校验 `visibleSeqs`/`evidenceRows`；不一致或利用率不降就回滚。
- 50 轮合成压力测试（100 条消息、3000 token 预算）：normal 进入 L3，压缩后利用率低于 100%，12 个 seq 全保留，首轮事实和第 98 轮仍在。
- `VT_QA_CONTEXT_L1` 仍是总开关，默认 `false`；当前 60 题利用率约 10%，不会触发。
- 说明：D4 的滞回是单次装配内的死区；跨轮低水位需要持久化压缩状态，D5 评估后再决定是否值得做。旧工具观察归档目前不适用于 one-shot 上下文，Agent 侧归档留到后续。
- 后端 **275 项**通过。

**Push：** `feat(context): 增加 L3 auto-compact 与回滚`

### D5：长会话评测与默认决策（1 天）

**目标：** 证明升级值得，再决定是否默认开启。

- 20/30/50 轮三组长会话；
- 对比：无压缩 vs L1/L2/L3；
- 指标：正确率、Faithfulness、引用有效率、context tokens、p95、成本、fallback；
- 60 题 A/B/C 回归；
- 更新技术笔记、开发清单、README/简历口径。

**验收：**

- 长会话 context token 降低 ≥30%；
- 正确率不下降超过 2pp；
- 引用有效率保持 100%；
- 成本/延迟不恶化；
- 若不达标，默认关闭并记录原因。

**最终结果（2026-12-05）：**

- 60 题 on/off（2500 token 试点预算）：无压缩正确 **47/60**、Faithful **50/60**；压缩后正确 **45/60**、Faithful **49/60**。正确率下降 **3.3pp**，超过 ≤2pp 的验收线。
- 60 题 token：无压缩平均 **1840.6**，压缩后 **1701.0**，只下降 **7.6%**；字符下降 **9.1%**，未达到 ≥30% 的目标。
- 60 题压缩级别：L1 51 题、L2 7 题、NONE 2 题；没有题进入 L3。L3 只在 20/30/50 轮合成和 50 轮 3000 token 压力测试中触发。
- 20/30/50 轮 live 会话：token 平均下降 **6.3% / 6.6% / 6.9%**；最大利用率约 **71.4%**，仍未进入 L3。
- 这说明在真实 60 题和当前 8k 字符上限下，压缩主要触发 L1/L2，token 收益有限，且有质量损失。
- **默认决策：保持 `VT_QA_CONTEXT_L1=false`、默认预算 16000。** 压缩只作为显式 opt-in，不设为默认；L3 auto-compact 保留在代码和单测中，等更长上下文/更低预算的真实场景再验证。
- 结论满足 D5 的“若不达标，默认关闭并记录原因”。
- 产物：[D5 汇总](evidence/qa-benchmark-60/context-d5-2026-12-05.json) · [60Q off](evidence/qa-benchmark-60/context-60-off-2026-12-05.json) · [60Q on](evidence/qa-benchmark-60/context-60-on-2026-12-05.json) · [judgments](evidence/qa-benchmark-60/context-60-judgments-2026-12-05.json)。

**Push：** `feat(context): 完成压缩评测与默认关闭决策`

### D6（可选）：语义摘要实验

只有当 D5 证明抽取式摘要不够时再做：

- 用模型生成动态摘要；
- 对比“省下的 token”与“摘要调用成本”；
- 建立引用保护与人工抽检；
- 不默认开启。

## 5. 测试与评测

### 5.1 单测

- TokenEstimator 边界：空串、中文、英文、JSON、超长；
- CompressionPolicy：50/70/85 边界、滞回、最小间隔、连续触发；
- CitationGuard：引用丢失、非法 seq、保护集超预算；
- ContextManifest：section 统计、压缩级别、回滚；
- 确定性：同输入重复压缩结果一致。

### 5.2 集成

- 真实 MySQL/Redis 会话；
- 20/30/50 轮长会话；
- 压缩后刷新恢复；
- 60 题 A/B/C 回归；
- Agent trace 中 manifest 可读。

### 5.3 指标

| 指标 | 目标 |
| --- | --- |
| 引用有效率 | 100% |
| 长会话 context token | 降低 ≥30% |
| 正确率 | 下降 ≤2pp |
| Faithfulness | 不下降 |
| p95 延迟 | 不高于当前 +10% |
| fallback | <10% |
| 压缩可复现 | 同输入同结果 |

## 6. 风险与回滚

| 风险 | 对策 |
| --- | --- |
| tokenizer 误差大 | 用 API usage 校准；误差 >15% 再引入 tokenizer |
| 阈值抖动 | 低水位 + 最小间隔 + 单测 |
| 压缩丢引用 | CitationGuard；失败回滚 |
| 摘要丢细节 | 抽取式优先；保护当前证据；人工抽检 |
| 成本反升 | 记录 compact 调用成本；D6 才考虑 LLM 摘要 |
| 旧会话不兼容 | flag 关闭时走旧路径；summary 格式兼容 |
| 60 题回归退化 | 每迭代跑固定子集；D5 全量 |

## 7. 每轮迭代的固定流程

```text
1. 开分支/确认当前 main 干净
2. 只做一个迭代范围
3. 写单测 + 集成测试
4. 跑该迭代验收命令
5. 更新技术笔记 / 开发清单
6. commit（一个迭代一个提交）
7. push origin main
8. 记录 commit hash 到本文件迭代状态表
```

失败处理：

- 验收不通过：不 push，修复或 revert；
- 发现超范围：拆到下一个迭代，不在本轮夹带；
- 压缩行为变化：先保持 flag 关闭，shadow 观察一轮。

## 8. 迭代状态

| 迭代 | 状态 | commit | 验收 |
| --- | --- | --- | --- |
| D0 观测与基线 | 已完成 2026-12-04 | D0 | 60Q token 基线已留档 |
| D1 token 预算与 manifest | 已完成 2026-12-04 | D1 | 校准误差 0.99%，269 项测试 |
| D2 L1 证据安全压缩 | 已完成 2026-12-04 | D2 | 270 项测试，seq 全保留 |
| D3 L2 窗口与摘要 | 已完成 2026-12-04 | D3 | 271 项测试，30 轮合成会话 |
| D4 L3 auto-compact | 已完成 2026-12-04 | D4 | 275 项测试，50 轮压力 |
| D5 长会话评测与默认决策 | 已完成 2026-12-05：未达标，默认关闭 | D5 | 60Q on/off + 20/30/50 live + 276 项测试 |
| D6 语义摘要（可选） | 未开始 | — | — |

## 9. 现在不做什么

- 不直接把预算改成 128k；
- 不默认开启 LLM 摘要；
- 不做跨视频记忆；
- 不做用户画像/长期向量记忆；
- 不为了“看起来高级”先写 auto-compact；
- 不在没有长会话指标前改默认路径。

## 10. 完成定义

- 每个迭代有独立提交和 push；
- 每个迭代有测试和验收记录；
- 压缩不破坏引用；
- 长会话 token 曲线可复现；
- 60 题回归通过；
- 技术笔记和开发清单同步更新；
- 简历只写在代码和评测中已经成立的数字。
