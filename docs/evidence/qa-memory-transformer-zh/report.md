# VideoTrace 会话与摘要验收

## 用户可见行为

打开已完成的 timeline 任务后，React 页面恢复该视频当前解析版本的会话。再次提问会追加到同一会话，点原来的引用仍能定位时间轴或原帧。接口恢复最近 50 条消息，模型的近期问答窗口为两轮。模型出错时，用户和助手消息一起回滚。遇到会话冲突，页面保留草稿并重新读取历史。[会话服务](../../../server/src/main/java/com/videotrace/parse/ConversationService.java) · [React 问答面板](../../../client/src/AskPanel.jsx)

问答使用当前证据和最多三行从库中重新读取的旧证据。历史和摘要帮助理解问题，引用范围由真正进入本轮的证据决定。超过六轮后，系统从已归档问答中摘录原文，最多 500 字，正常在第 7、10、13 轮后更新；最近两轮独立保留。问答提交后，摘要在独立事务中更新。摘要计算无需额外模型调用。重新提到首轮时，会用首轮原问题重新检索视频。[记忆实施计划](../../agent-memory-plan.md) · [摘要实现](../../../server/src/main/java/com/videotrace/parse/ConversationSummary.java)

## 十组短对话

在同一冻结课程的十个独立任务上，每组运行两轮 `deepseek-flash`。每轮通过 HTTP 重新读取会话，比对问题、答案、消息 ID 与引用，再用恢复得到的会话 ID 继续。判分依据为事先冻结的答案要点、真实模型答复和视频原文。内容判分由 Codex 辅助完成。[冻结题单](dialogues.json) · [逐题语义判断](short-judgments.json) · [完整指标与计数口径](short-report.json)

| 检查项 | 首次结果 |
| --- | ---: |
| 双轮消息与引用恢复 | 20/20 轮 |
| 上轮引用的原始行进入追问上下文 | 8/8 个指代追问 |
| 预期作答证据的时间区间进入追问上下文 | 7/8 个指代追问 |
| 最终答案正确且有依据 | 6/8 个指代追问，10 组总计 8/10 |
| 引用有效，单轮调用不超过两次 | 32/32 条，20/20 轮 |
| 端到端延迟 p50 / p95 | 1.733 s / 2.733 s |
| 上下文 p95 | 3,508 字符 |
| 使用另一任务的会话 ID | 409，目标会话消息一致 |

M03 认出了用户指的研究方向，却只引到提出问题的第 62 行，遗漏了第 63 行给出的准确位置。M08 受到上一轮训练材料的影响，首次检索没找到编码器和解码器的分工。修复范围切换后，在同题双轮复核中召回第 46 行并答对分工；开头另提语音合成，属于多余内容。以上计分保留首轮失分。独立新话题 M09 和材料不足的 M10 均答对。[M08 修复复核](scope-recheck.json)

M01 的两项消融分别移除历史、上轮原始证据，保留相同追问解析规则。完整组答出讲者说了 1500 小时，两项对照均拒答。三个配置下作答证据都在可见行中，每配置只运行这一题一次。[无历史](short-no-history.json) · [无上轮证据](short-no-evidence.json)

## 十三轮摘要对照

在两份新任务上运行相同的 13 轮问题。两组使用相同的首轮回查规则，唯一配置差异是是否计算和使用摘要。每轮都检查恢复内容与引用。第 8、13 轮是提前确定的早期事实检查点。[冻结对话](long-dialogue.json) · [完整结果、引用与用量](long-report.json)

| 检查项 | 有摘要 | 无摘要 |
| --- | ---: | ---: |
| 消息与引用恢复 | 13/13 | 13/13 |
| 引用有效 | 27/27 | 28/28 |
| 上下文 p95 / 最大值 | 4,122 字符 | 3,878 字符 |
| 输入 token p95 / 最大值 | 2,006 | 2,057 |
| 第 1 轮 → 第 13 轮输入 token | 1,736 → 1,756 | 1,736 → 1,716 |
| 端到端延迟 p95 | 2.355 s | 2.135 s |
| 第 13 轮回忆第一轮的数字和含义 | 答对 1500 小时，引用第 12 行 | 拒答 |

第 13 轮两组都有第 12 行可引用，有摘要组另收到 47 字的首轮摘录。最后保存的摘要共 422 字，游标到第 11 轮。四条摘录均可逐字对应原问答或其前缀。只采信最终快照。一次长对话足以检验这条流程，跨视频的效果仍需更多样本。[最终摘要快照](long-summary-checkpoints.json) · [检查点评审](long-judgments.json)

第 8 轮两组首次都拒答。用户从文法树回到先前的乡土剧案例时，原规则仍带入上一轮问题。修复后，用同一对照组前 7 轮的 14 条原始消息重建独立会话，只重放第 8 轮。新答复指出杂讯、音乐以及字幕与声音未对齐，引用第 12、13 行；最近历史与上轮证据均为空。[第 8 轮独立复核](long-topic-recheck.json)

## 复算与重跑

在仓库根目录运行以下命令可使用归档的作答、评审和公开时间窗重新计算两份报告。若要把每条引用与私有原始行和帧来源再次核对，可附加 `--timeline /path/to/timeline.json`，该时间轴必须匹配冻结指纹。

```sh
python3 scripts/score-memory.py --out /tmp/vt-short-report.json
python3 scripts/score-long-memory.py --out /tmp/vt-long-report.json
```

重新采集时，按单轮语料说明在独立 Compose 中导入课程、附加 139 秒原帧并启动索引。`prepare_dialogue_tasks.py` 为每个短场景和长测对照准备独立任务 ID。等各任务索引 `READY` 后，启用 `VT_QA_DEBUG=true` 并运行采集器。采集器要求每个新场景的 GET 会话先返回 204。[单轮语料与运行方法](../qa-context-transformer-zh/report.md)

```sh
E=docs/evidence/qa-memory-transformer-zh
python3 "$E/prepare_dialogue_tasks.py" --compose-dir "$STACK_DIR" --project-name "$STACK_NAME" \
  --source-task "$TASK_ID" --out "$RUN_DIR/tasks.json"
python3 scripts/eval-memory.py --tasks "$RUN_DIR/tasks.json" --base-url "$APP_URL" \
  --out "$RUN_DIR/short-memory.json"
```

两个 M01 对照分别把 `tasks.json` 中 `no-history`、`no-evidence` 对应的 ID 映射到单项文件的 `M01` 键，并用 `--only M01 --variant no-history` 或 `--only M01 --variant no-evidence` 采集。两个实例分别设置 `--videotrace.qa.include-history=false` 或 `--videotrace.qa.include-previous-evidence=false`。长测把对应任务 ID 映射到 `long`，传入 `--cases "$E/long-dialogue.json"`，对照实例设 `--videotrace.qa.include-summary=false`。

本批短对话 JAR 的 SHA-256 为 `4fa4f9943e9e17d0e09418545e6885701c5d058a42419465d21159fddbf957d1`。长对话两组及 M08 复测的 JAR 为 `51b87736a61869028ea7824c08e27063b7144bd39f8e8fbc3e592367b1a3c7f1`。两项定向修复保留独立记录，未重新计算原批次的成绩。
