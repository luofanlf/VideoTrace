# Agent M2 视觉工具与调查过程

2026-12-04 · 32 分钟课程任务 155 · `read_frames` + trace 持久化 + AskPanel 调查过程

## 结论

M2 的代码链路已经跑通：`read_frames` 能从当前任务读取原帧并作为图片送入模型；`qa_agent_run` 会保存状态、轮数、工具次数和 trace；历史消息接口能返回 `agent`；AskPanel 默认折叠，点击展开，刷新后仍能回看。

视觉题只做了单题探针 Q16（“好”字下方圆点颜色）。Agent 在 trace 中明确调用了 `read_frames`，回答“蓝色”；参考答案是“浅蓝色”，按严格口径只算部分正确。one-shot 在同一任务上也会因为视觉关键词抓取 1 张原帧，并回答“蓝色”，所以这题不能证明“Agent 比 one-shot 更好”，只能证明**画面通路和引用通路可用**。30 题 A/B/C 对照和 B/C 消融尚未跑。

## Q16 视觉题

- 任务 155 追加第 139 秒原帧（JPEG 33,050 字节，SHA-256 `dc9c1c05376af7c72e734d473f264969876370a029e718ba8d103324e01069fa`），覆盖 120–150 秒的时间轴行 #4 增加 FRAME 来源。
- Agent：3 轮 Plan、2 次工具（`search` + `read_frames`），读取 #4 的 1 张原帧，引用 #4，引用校验通过。回答区分了“好”字的圆点和旁边的红色激光点，但只说“蓝色”，没有说“浅蓝色”。
- one-shot：`trace.framesFetched=1`、2 次模型调用，回答“蓝色”，引用校验通过。
- 结论：视觉工具被模型实际选择并执行；原帧接口、图片输入、引用和页面链路都通了。颜色精确度仍需更清晰的视觉题标注和放大裁剪，当前不能归因于 Agent 的收益。

原始回答和 trace：[m2-q16-2026-12-04.json](m2-q16-2026-12-04.json)。

## trace 持久化与历史恢复

- `AgentRunStore` 在 `/ask` 的 Agent 分支创建 `qa_agent_run`，完成后写入 `status`、`iterations`、`tool_calls`、token、`elapsed_ms` 和 `trace_json`，回答消息保存后回填 `message_id`。
- `ConversationStore` 的历史查询按 `message_id` 取最新一条 trace，反序列化成 `AgentTrace`；`ConversationService.History` 的助手消息因此带 `agent`。
- MySQL 集成用例 20/20 通过，包含：启用 Agent 的回答保存后，`qa_agent_run.status=SUCCEEDED`、`message_id` 回填，历史消息的 `agent.status` 可读。
- 浏览器用例 8/8 通过：回答下方出现“调查过程”按钮，默认 `aria-expanded=false`；点击后显示“先检索尾段”等步骤；刷新并从历史恢复后仍能展开；`read_range` 步骤的时间链接能跳到时间轴锚点。

## 回归

| 范围 | 结果 |
| --- | --- |
| 后端 | 264 项，0 失败，0 跳过（真实 MySQL/Redis/fixtures/FFmpeg） |
| 前端单测 | 27 项通过 |
| Chromium 场景 | 8 项通过 |
| MySQL 迁移 | 11 个（含 V11 `qa_agent_run`） |

本轮改动：

- `read_frames` 工具、`AgentFrame`、`AgentKnowledge.readFrames`、最多 2 张原帧、512 KiB 上限。
- `AgentModel` 支持图片输入，`AgentModelAdapter` 转成 Spring AI `Media`；Plan 提示会列出“图 1 对应 [#seq]”。
- `AgentRunStore` 与历史消息 `agent` 字段。
- `AgentTrace.jsx`、AskPanel 折叠面板、浏览器场景和 CSS。

## 仍未完成

- 30 题 A/B/C 已完成：A 21/30、B/C 25/30，C 忠实 29/30；成本 2.40 倍、跨章/全局未赢，Agent 保持 opt-in。[共享 benchmark 报告](../qa-benchmark-30/report.md)
- 视觉题样本只有 Q16 一题，且参考答案要求“浅蓝色”，当前回答只到“蓝色”。需要增加图表/颜色题和原帧裁剪再判断视觉收益。
- Q14 的跨章 Add & Norm 缺口仍在；M1 报告中的章节索引/finalization 试验尚未做。
