# Agent 记忆 Phase A · 单轮作答对照

## 正式结果

2026-12-01，两组各完成 20 个主评请求和 1 个全片补充请求。每个请求均在第一次调用 `/ask` 时收到有效响应。模型补帧或格式纠正会产生第二次模型调用。表中的耗时覆盖检索和全部作答调用，token 来自供应商响应。盲评由 Codex 按冻结要点、所引原文和原帧逐条完成，未进行独立人工复核。

| 20 题主评 | 仅证据行 | 证据行与大纲 |
| --- | ---: | ---: |
| 答案正确 | 17/20 | 18/20 |
| 引用有效 / 有语义支撑 | 38/38 · 38/38 | 38/38 · 38/38 |
| 两道材料不足题正确拒答 | 2/2 | 2/2 |
| 上下文字符 p95 | 3,051 | 3,232 |
| 端到端延迟 p50 / p95 | 1.02 s / 2.18 s | 1.20 s / 2.52 s |
| 总输入 / 输出 token | 30,479 / 1,348 | 32,419 / 1,423 |

Q13、Q14 两组都完整答对。全片补充题 S01 从 2/3 要点增至 3/3。仅证据行组列出了编码器构件，加入大纲后还说明了在自注意力输入端加入位置编码，并引用第 59 行。三道题均保留了原有要点。该单次配对观察通过预定门槛。[20 题逐题报告](main-report.json) · [全片补充报告](supplement-report.json) · [门槛判定](phase-a-decision.json)

含大纲组错在 Q02 和 Q16。Q02 未解释无书写系统语言的转写瓶颈。Q16 中两组都取到了第 139 秒原帧，却都没答出颜色。正式评测后另做一次诊断，仅给附图调用增加“直接观察原图，图上细节可作为对应行的证据”的说明，模型答出蓝色并引用第 4 行；原图中的圆点为浅蓝。表格保留原始失分。正式评测两个实例使用同一个 JAR，SHA-256 为 `dde8bfa6489726fc3ed23b5d99d9c63488172d42abc1fe0350caf410c84bd0f2`。

## 样本与对照

样本为李宏毅《Transformer（上）》32 分 48 秒。实验复用已冻结的 884 条字幕、66 行时间轴、3 章大纲和 20 道题。视觉题 Q16 另使用课程 139 秒的原帧，评测库将它挂在覆盖该时刻的第 4 行。两个实例共用课程数据库、真实 BGE-M3 索引、检索代码和 `deepseek-flash` 作答模型，只切换 `VT_QA_INCLUDE_OUTLINE`。实验从已发布的字幕时间轴开始。[题单](../bge-m3-transformer-zh/questions.jsonl) · [来源与哈希](../bge-m3-transformer-zh/source.json)

主评里的 Q13、Q14 都走跨章路由。为覆盖全片总结，作答前从已有路由探针选定一题 S01，冻结三个要点。主评的分母保持 20。对 Q13、Q14、S01 逐项比较：至少一项增加有原始引用支持的正确要点，或修正为有完整证据支持的正确答案，同时三题均未丢失已有要点，才认定这组样本观察到改善。每题每组一次正式作答，结论限于这份题单。[全片补充题](full-video-probe.jsonl)

## 复现

1. 按冻结语料说明创建隔离实例并准备 `CORPUS_DIR`。先启动后端完成数据库迁移，导入课程并等索引变为 `READY`。在该环境中使用 `attach_frozen_frame.py` 附加经 SHA-256 验证的 139 秒原帧，再确认帧接口返回 JPEG。[导入说明](../bge-m3-transformer-zh/repro/IMPORT.md) · [视觉题夹具](../bge-m3-transformer-zh/repro/attach_frozen_frame.py)
2. 以相同 JAR、模型与数据启动两个后端，并设置 `VT_QA_DEBUG=true`。分别设 `VT_QA_INCLUDE_OUTLINE=false` 和 `true`。在仓库根目录运行下列命令，`ROWS_URL` 和 `OUTLINE_URL` 分别指向这两个实例。`RUN_DIR` 是本地实验目录。盲评表包含原文，评审结束可导出只含评分的记录。

```sh
Q=docs/evidence/bge-m3-transformer-zh/questions.jsonl
S=docs/evidence/qa-context-transformer-zh/full-video-probe.jsonl
mkdir -p "$RUN_DIR"
for arm in rows-only rows-outline; do
  case "$arm" in rows-only) url="$ROWS_URL" ;; rows-outline) url="$OUTLINE_URL" ;; esac
  for set in main supplement; do
    case "$set" in main) questions="$Q" ;; supplement) questions="$S" ;; esac
    python3 scripts/eval-answers.py collect --base-url "$url" --task-id "$TASK_ID" \
      --variant "$arm" --model deepseek-flash --frozen-rows "$CORPUS_DIR/rows-zh-CN.json" \
      --questions "$questions" --timeline-out "$RUN_DIR/timeline.json" \
      --continue-on-error --out "$RUN_DIR/$set-$arm.json" || exit $?
  done
done
```

当前服务用仅在 QA 调试模式开放的 `/ask-single` 独立作答，每题使用空会话。原实验在尚无会话的 Phase A 版本使用 `/ask`；对该历史版本采集需显式添加 `--legacy-single-endpoint`。`collect` 保存每次 HTTP 作答的结果。可归属于单题的 408、429、502、504 会写入记录；`--continue-on-error` 允许继续同一题集，仍有失败题时退出码为 2。排查后以原命令追加 `--retry-errors` 可补做失败题，首试和重试的可用性分开统计。两组和两个题集收齐后再进行盲评。

```sh
for set in main supplement; do
  case "$set" in main) questions="$Q" ;; supplement) questions="$S" ;; esac
  python3 scripts/eval-answers.py review --questions "$questions" \
    --runs "$RUN_DIR/$set-rows-only.json" "$RUN_DIR/$set-rows-outline.json" \
    --timeline "$RUN_DIR/timeline.json" --key "$RUN_DIR/$set-key.json" --out "$RUN_DIR/$set-review.json"
done
```

评审者按盲评表逐条填写答案正确性、拒答、各要点及每条引文的支撑情况。跨章和全片三题还需填写 `supportedBy`；Q16 要对照原帧。填完 `reviewer` 与每项理由后运行下面的评分命令。

```sh
for set in main supplement; do
  case "$set" in main) questions="$Q" ;; supplement) questions="$S" ;; esac
  python3 scripts/eval-answers.py score --questions "$questions" \
    --runs "$RUN_DIR/$set-rows-only.json" "$RUN_DIR/$set-rows-outline.json" \
    --key "$RUN_DIR/$set-key.json" --review "$RUN_DIR/$set-review.json" \
    --portable-out "$RUN_DIR/$set-judgments.json" --out "$RUN_DIR/$set-report.json"
done
python3 scripts/eval-answers.py combine --main-report "$RUN_DIR/main-report.json" \
  --probe-report "$RUN_DIR/supplement-report.json" --out "$RUN_DIR/phase-a-decision.json"
```

`combine` 会从逐题记录重算指标，返回 0 表示通过，2 表示证据尚未满足 Phase B 门槛。

## 首轮试跑

协议诊断前的五次请求中，仅证据行组答出 Q01–Q03，Q04 返回 502；含大纲组 Q01 返回 502。这批请求单独留档，未用于推算准确率或语义支撑率。[首轮记录](pilot.json)

## 回放已归档的评分

目录内保留了两组原始回答、trace、逐题评分和盲评结束后的编号映射。重新导入相同的冻结时间轴与视觉帧后，可用 `rescore` 通过回答、题签和时间轴指纹复核历史评分。用 `combine` 复核两个报告即可得到相同的判定。

```sh
E=docs/evidence/qa-context-transformer-zh
for set in main supplement; do
  case "$set" in main) questions="$Q" ;; supplement) questions="$S" ;; esac
  python3 scripts/eval-answers.py rescore --questions "$questions" \
    --runs "$E/$set-rows-only.json" "$E/$set-rows-outline.json" \
    --timeline "$RUN_DIR/timeline.json" --key "$E/$set-key.json" \
    --judgments "$E/$set-judgments.json" --out "$RUN_DIR/$set-rescored.json"
done
```
