# 30 题共享 QA 评测：RAG vs Agent A/B/C

2026-12-04 · 李宏毅《Transformer（上）》冻结字幕 · 30 题 · A/B/C 各 30 次请求

## 结论

30 题是同一套共享 benchmark：A 是 one-shot RAG，B 是禁用 `read_frames` 的 Bounded ReAct，C 是启用 `read_frames` 的 Bounded ReAct。

**方向性结果：Agent 比 one-shot RAG 更好；但 30 题还不足以做统计显著结论，而且成本超预算。**

- 严格正确率：A **21/30（70.0%）**，B **25/30（83.3%）**，C **25/30（83.3%）**。C 第二次盲评是 27/30，Q28 的颜色判定在两次评审间摆动；单次严格值用 25。
- 引用有效率：三组都是 **30/30**，正文标记与引用一致；fallback 全为 **0**。
- C 的 Faithfulness **29/30（96.7%）**，A/B 都是 **27/30（90%）**；幻觉率从 10% 降到 3.3%，但样本小、不显著。
- Agent 对 RAG 的正确率提升 **+13.3 个百分点**，配对 bootstrap 95% CI 约 **[-3.3, +30.0]**，McNemar p≈0.29；不能宣称显著。
- 成本：B/C 的 token 约为 A 的 **2.31/2.40 倍**，p95 延迟约 **2.5–3.3 倍**；超过“≤2 倍”的预设门槛。
- 跨章和全局题没有赢：C 跨章 1/2（A/B 2/2），B/C 全局 0/2（A 1/2）。
- **验收结论：Agent 可以作为 opt-in 模式保留，但不建议设为默认。** 30 题只能做方向性判断；要对外宣称稳定收益，需要 60 题（30 开发 + 30 hold-out）和更多视频。

## 一、Benchmark

| 项 | 值 |
|---|---|
| 任务 | `taskId=155`，66 行时间轴、3 章、1968 秒 |
| 题量 | 30 |
| 来源 | 20 道已有 RAG 题 + 10 道新增题，同一段课程 |
| 冻结文件 | [questions.jsonl](questions.jsonl) |
| 题单 SHA-256 | `a0e44bfaa48ca237141434af0dfaa3cfbb73d1b5a6ba08ec01577ac15a21a0b3` |
| 视觉帧 | 第 139 秒，JPEG SHA-256 `dc9c1c05376af7c72e734d473f264969876370a029e718ba8d103324e01069fa` |
| 分组 | single_hop 14、temporal 4、cross_chapter 2、global 2、counting 2、causal 2、visual 2、unanswerable 2 |

## 二、A/B/C 定义

| 组 | 系统 | 入口 |
|---|---|---|
| A | 现有 one-shot RAG | `/ask-single`，每题空会话 |
| B | Bounded ReAct，禁用 `read_frames` | `/ask`，`VT_QA_AGENT_FRAMES=false`，每题新建会话 |
| C | Bounded ReAct，启用 `read_frames` | `/ask`，`VT_QA_AGENT_FRAMES=true`，每题新建会话 |

同一 MySQL、Redis、Qdrant、BGE-M3 索引、DeepSeek `deepseek-flash` 和同一份 30 题；A 与 C 跑在 19090，B 跑在 19091。

## 三、指标定义

- **correct**：参考答案的关键点是否齐全且正确；语义等价即可，多余但不矛盾不扣；无答案题必须拒答。由 DeepSeek judge 单轮判定，人工抽查争议题。
- **faithful**：答案事实是否能由引用原文/参考要点支持；正确拒答算忠实；视觉题如果颜色/画面细节与参考一致，视为画面支持。
- **citation precision / recall**：引用行与 gold 区间相交的比例；recall 是 gold 区间被引用覆盖的比例。
- **context precision / recall**：仅 A 有完整 `trace.citableLines`；B/C 的最终证据没有通过 API 暴露全部行号，因此只报 citation 指标。
- **hal**：1 - faithful 率。
- **token**：A 用 trace 的 prompt/completion，B/C 用各 Plan 步骤 token 之和。

## 四、主结果

| 指标 | A one-shot | B Agent 无帧 | C Agent 有帧 |
| --- | ---: | ---: | ---: |
| 严格正确 | 21/30（70.0%） | **25/30（83.3%）** | **25/30（83.3%）** |
| Faithful | 27/30（90.0%） | 27/30（90.0%） | **29/30（96.7%）** |
| 幻觉率 | 10.0% | 10.0% | **3.3%** |
| 引用有效率 | 30/30 | 30/30 | 30/30 |
| Citation Precision | **0.690** | 0.639 | 0.615 |
| Citation Recall | 0.851 | 0.875 | 0.875 |
| Context Precision | 0.204 | — | — |
| Context Recall | 0.940 | — | — |
| fallback | 0/30 | 0/30 | 0/30 |
| 平均 Plan 轮数 | — | 2.20 | 2.27 |
| 平均工具调用 | — | 1.20 | 1.27 |
| 平均延迟 / p95 | **1.23s / 2.20s** | 3.28s / 7.35s | 3.32s / 5.49s |
| token 总量 | **52,555** | 121,171 | 126,287 |
| token 倍数 | 1.00x | 2.31x | 2.40x |

C 第二次盲评是 27/30、30/30 faithful；A/B 不变。两次评审的差异集中在 Q15、Q28、Q02-B、Q22-A，属于单题边界判定。报告主表用第一次严格值，避免把“调 judge”当成提升。

## 五、分题型

| 组 | 题数 | A | B | C |
| --- | ---: | ---: | ---: | ---: |
| single_hop | 14 | 10 | 13 | **14** |
| temporal | 4 | 2 | **4** | 3 |
| causal | 2 | 1 | **2** | **2** |
| counting | 2 | 2 | 2 | 2 |
| unanswerable | 2 | 2 | 2 | 2 |
| visual | 2 | 1 | 0 | 1 |
| cross_chapter | 2 | **2** | **2** | 1 |
| global | 2 | **1** | 0 | 0 |

Agent 的收益主要在单跳、时序和因果；跨章/全局仍是弱点。视觉严格值 C 只比 B 多 1 题（Q16），因为 Q28 的“浅黄/浅蓝/浅绿”被严格判为缺少“浅”字，第二次评审判对。A 在 Q28 上反而答对，说明 one-shot 也会取原帧，视觉不是 Agent 独占能力。

## 六、配对比较

| 对比 | 正确率差 | 95% CI | McNemar p | 忠实差 |
| --- | ---: | --- | ---: | ---: |
| A → B | +13.3pp | [-3.3, +30.0] | 0.289 | 0.0pp |
| A → C | +13.3pp | [-6.7, +33.3] | 0.344 | +6.7pp |
| B → C | 0.0pp | [-13.3, +13.3] | 1.000 | +6.7pp |

结论：**方向性提升存在，但在 30 题上不显著；B 与 C 的正确率没有差异。**
C 的忠实度更高，但 CI 跨 0；30 题不足以证明幻觉率稳定下降。

## 七、视觉题

- **Q16**：B 拒答；A 答“蓝色”；C 答“浅蓝色”，并区分了红色激光点。C 正确，A 严格判错，B 错误。
- **Q28**：B 拒答；A 答“浅黄/浅蓝/浅绿”，正确；C 答“黄/蓝/绿”，第一次评审因缺“浅”判错，第二次判对。严格计 C 0，宽松计 C 1。
- 结论：`read_frames` 确实让 Agent 能补上 B 没有的画面信息；但 A 的 one-shot 视觉关键词路径也会取帧，所以 **C > B，不等于 C > A**。视觉收益需要更多题和更细的视觉标注。

## 八、失败样例

- **Q14 跨章**：A 正确；B/C 都遗漏编码器/解码器分工或 Add & Norm 的一点。3 轮/12 行证据仍偏紧。
- **Q15**：C 只答 Power Normalization，遗漏“移动 LayerNorm 位置”；A/B 正确。
- **Q23**：C 只列出 Encoder/Decoder，未说明分工；B 正确。
- **Q21 全局**：三组都只覆盖部分主题，均判错。
- **Q02/Q06/Q07/Q09/Q17**：A 的 one-shot 失败，B/C 通过检索/补查答对，是 Agent 的真实收益。

## 九、验收清单

| 验收项 | 结果 |
| --- | --- |
| 30 题共享 benchmark 冻结 | ✅ 30 题、哈希、视觉帧 |
| 引用 100% 有效 | ✅ 三组 30/30 |
| fallback <10% | ✅ 0/30 |
| Agent 总量不低于 one-shot | ✅ 方向性 25 vs 21，但统计不显著 |
| 单跳/时序/因果有收益 | ✅ 单跳 14 vs 10；时序 4 vs 2；因果 2 vs 1 |
| 跨章/全局不下降 | ❌ C 跨章 1/2 vs A/B 2/2；全局 0/2 vs A 1/2 |
| 视觉 C 优于 B | ✅ 1/2 vs 0/2（Q16 精确到浅蓝） |
| Faithfulness/幻觉改善 | ⚠️ 96.7% vs 90%，不显著 |
| 成本 ≤2× | ❌ token 2.40×，p95 延迟 2.5–3.3× |
| 统计可信 | ❌ 30 题 CI 跨 0，需 60 题 hold-out |

## 十、决策

**保留 Agent 为 opt-in，不设为默认。**
30 题支持“Agent 在单跳/时序/因果和视觉取证上有方向性收益”，但不支持“全面优于 one-shot”或“成本可接受”。

M3 的下一步按优先级：

1. 建 30 道 hold-out（2 段新视频 × 15 题），形成 60 题最终评测；dev 调参、hold-out 只验收。
2. 修 Q14/Q15/Q23：章节索引进入 Plan、让多部分问题能限定章节或补一次 finalization。
3. 压成本：减少每轮重复证据，目标 token ≤2×、p95 ≤1.5×。
4. 视觉题扩到 4–6 道，严格标注颜色/图表/动作，并区分 A 的自动取帧与 C 的 `read_frames`。
5. judge 规范化：两次评审取一致结果，争议题人工裁决；报告 judge 版本和 agreement。

## 十一、复现与产物

- 题单：[questions.jsonl](questions.jsonl)
- 来源与哈希：[source.json](source.json)
- 原始 A/B/C 回答与 trace：[run-a-b-c-2026-12-04.json](run-a-b-c-2026-12-04.json)
- 第一轮 judge：[judgments-a-b-c-2026-12-04.json](judgments-a-b-c-2026-12-04.json)
- 第二轮 judge：[judgments-a-b-c-2026-12-04-pass2.json](judgments-a-b-c-2026-12-04-pass2.json)
- 汇总指标：[metrics-a-b-c-2026-12-04.json](metrics-a-b-c-2026-12-04.json)
- 采集脚本：[eval-qa-benchmark.py](../../../scripts/eval-qa-benchmark.py)
- Judge 脚本：[judge-qa-benchmark.py](../../../scripts/judge-qa-benchmark.py)

复现时启动两个应用：19090 为 C/A，19091 设 `VT_QA_AGENT_FRAMES=false` 为 B，再运行采集和 judge。Judge 使用 `deepseek-flash`、temperature 0、固定 prompt；它不是独立人工标注，报告中的“正确/忠实”应和人工抽查一起读。
