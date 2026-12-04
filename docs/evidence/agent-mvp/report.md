# Agent M1 有界 ReAct 十题对照

2026-12-04 · 李宏毅《Transformer（上）》冻结字幕 · 10 道文本题 · Agent 与 one-shot 各 10 次请求

## 结论

同一批题、同一份冻结时间轴和同一作答模型下，Agent 与 one-shot 的严格正确率都是 **9/10**，引用有效率都是 **100%**，Agent 没有发生回退（0/10）。单跳题 Agent 为 **8/8**，one-shot 为 **7/8**；跨章题 Agent 为 **1/2**，one-shot 为 **2/2**。因此“十题总量不低于 one-shot”成立，但跨章题还没有赢，Q14 只答出三个要点中的两个。

这轮也暴露了两个实现问题，已在代码中修正后重跑：

- **搜索命中行不一定带相邻行。** 首次 Q06 只拿到 #31，答成“材料没有给出模型名”；给 `search` 增加即刻相邻行后，拿回 #32，答案与 one-shot 一致。
- **证据账本只保留最早 12 行会丢掉后续检索。** Q14 第二轮补查解码器/Add & Norm 时，旧实现把新行丢掉。改成“旧证据前 4 行 + 新工具前 3 行和最后 1 行 + 时间分层抽样”后，后续检索的行不会再被整体丢掉；Q14 因此拿回了编码器/解码器，但 Add & Norm 的 #60 仍未进入最终证据，仍缺一个要点。

## 环境与题单

- 时间轴：从冻结字幕导入的 66 行、3 章、1968 秒；`rows-zh-CN.json` SHA-256 `ed2ae3ee53cb2598765d434093d04067052bfefbc4d0defebded86e39292adb8`，章节 SHA-256 `ab2b7edec901ce90b239fc06e9959714820d9e1a84a6124074e34bac7e4383ad`。
- 本机任务 `taskId=155`；应用使用 `VT_QA_AGENT=true`、`VT_QA_DEBUG=true`，DeepSeek `deepseek-flash`，BGE-M3 revision `5617a9f61b028005a4858fdac845db406aefb181`，Qdrant 1.18.2。
- 题单：Q01、Q02、Q03、Q05、Q06、Q07、Q08、Q09、Q13、Q14。每题 Agent 新建会话；one-shot 走调试端点 `/ask-single`，不读取对话历史。
- 评分：严格按 `questions.jsonl` 的 `reference_answer` 要点逐题人工核对（单轮，同一助手）。Q14 缺一个要点，按不通过计。引用通过与已发布时间轴逐行比对，并核对正文 `[#n]` 与 `citations`。

## 逐题结果

| 题号 | 类型 | Agent | one-shot | Agent 轮/工具 | Agent ms | 引用 | 备注 |
| --- | --- | :---: | :---: | ---: | ---: | :---: | --- |
| Q01 | paraphrase | ✓ | ✓ | 2/1 | 3103 | ✓ | |
| Q02 | fact | ✓ | ✗ | 2/1 | 5410 | ✓ | one-shot 返回“现有材料不足以回答”，未利用 #8 |
| Q03 | exact | ✓ | ✓ | 2/1 | 2547 | ✓ | |
| Q05 | paraphrase | ✓ | ✓ | 2/1 | 2764 | ✓ | |
| Q06 | exact | ✓ | ✓ | 2/1 | 2535 | ✓ | 邻行展开后补齐 #32；展开前曾答成材料不足 |
| Q07 | paraphrase | ✓ | ✓ | 2/1 | 2709 | ✓ | |
| Q08 | reason | ✓ | ✓ | 2/1 | 2862 | ✓ | |
| Q09 | exact | ✓ | ✓ | 2/1 | 2759 | ✓ | |
| Q13 | cross_chapter | ✓ | ✓ | 2/1 | 2448 | ✓ | |
| Q14 | global | 部分 | ✓ | 3/2 | 5328 | ✓ | Agent 覆盖输入/目标与编码器/解码器，缺 Add & Norm 的 layer norm 一步 |

严格计数：Agent 9/10，one-shot 9/10。原始回答、引用、trace 与逐题核对在 [JSON](m1-10q-2026-12-04-v2.json) 和 [评分表](m1-10q-review.json)。

## 指标

| 指标 | Agent | one-shot | 说明 |
| --- | ---: | ---: | --- |
| 严格正确率 | 9/10 | 9/10 | Q14 部分 vs Q02 失败 |
| 单跳题正确率 | 8/8 | 7/8 | Q02 one-shot 未答 |
| 跨章题正确率 | 1/2 | 2/2 | Q14 Agent 缺一点 |
| 引用有效率 | 10/10 | 10/10 | 行号、时间、正文标记均一致 |
| fallback | 0/10 | — | 本轮无回退 |
| 平均 Plan 轮数 | 2.1 | — | 目标 ≤2.5 |
| 平均工具调用 | 1.1 | — | 目标 ≤2 |
| 平均 / p95 延迟 | 3.25s / 5.41s | 1.21s / 2.03s | 本地、热索引、无并发 |
| 模型 token 总量 | 39,350 | 17,613 | 约 2.23 倍，略高于 ≤2 倍目标 |

延迟是本地单请求热索引结果，不含冷启动、索引构建和并发排队；token 数来自每条回答的 trace 汇总。正确率来自同一助手的一次人工核对，不是独立多人标注，也不是自动语义评分。

## 为什么 Q14 没通过

Q14 要求三块证据：乡土剧训练输入/目标、编码器/解码器分工、Add & Norm 的两步。Agent 在 3 轮内做了两次检索：第一轮拿乡土剧，第二轮拿编码器/解码器；最后一轮证据里没有保留 #60 的 layer norm 原文，只能 final，并在答案里说明 Norm 未确认。one-shot 的章节路由和邻居扩展在一轮里同时带上了 #45、#46、#60，所以答对。

可能的下一次试验，按优先级：

1. 在 Plan 状态里给出紧凑章节索引（章节号、标题、起止时间），让模型能把第二次 `search` 限定到第 2、3 章，或直接 `read_range` 读 Add & Norm 附近。
2. 为多部分问题保留一次“finalization”模型调用，允许 3 次工具后仍能基于已有证据作答；这会把模型调用预算从 4 提到 5，需要先重新确认成本上限。
3. 降低重复提示和证据文本的 token 开销，把 2.23 倍压回 ≤2 倍。

## 复现

应用侧：

```sh
VT_QA_AGENT=true VT_QA_DEBUG=true \
VT_PARSE_PIPELINE=timeline \
VT_EMBEDDING_BASE_URL=http://127.0.0.1:19434/v1 \
VT_QDRANT_URL=http://127.0.0.1:16333 \
VT_QDRANT_COLLECTION=videotrace_agent_eval \
java -jar server/target/videotrace.jar
```

评测：

```sh
python3 scripts/eval-agent.py \
  --base-url http://127.0.0.1:19090 \
  --task-id 155 \
  --questions docs/evidence/bge-m3-transformer-zh/questions.jsonl \
  --output docs/evidence/agent-mvp/m1-10q-2026-12-04-v2.json
```

冻结字幕的原始 SRT、`rows-zh-CN.json` 和章节来源见[四组检索报告](../bge-m3-transformer-zh/report.md)与[导入说明](../bge-m3-transformer-zh/repro/IMPORT.md)。本报告只使用文本题；`read_frames` 视觉题 Q16 见[M2 记录](m2-visual-and-trace.md)，30 题完整评测见[共享 benchmark 报告](../qa-benchmark-30/report.md)；60 题（30 dev + 30 holdout）见[60 题报告](../qa-benchmark-60/report.md)。
