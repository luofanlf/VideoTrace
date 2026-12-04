package com.videotrace.parse.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.QaMemory;
import com.videotrace.parse.TaskStore;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Bounded ReAct loop for timeline questions.
 *
 * <p>The model may choose one tool per Plan round, but this class owns the whitelist, argument
 * limits, budget, duplicate detection, citation validation and one-shot fallback. A repair call is
 * allowed at most once per question; after that an invalid or failed step falls back.
 */
@Service
public class AgentOrchestrator implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AgentOrchestrator.class);
    private static final Pattern CITATION = Pattern.compile("\\[#([0-9]+)\\]");
    private static final String INSUFFICIENT = "现有材料不足以回答。";

    private final AgentSettings settings;
    private final AgentToolRegistry tools;
    private final AgentModel model;
    private final ObjectMapper json;
    private final ExecutorService modelCalls = Executors.newVirtualThreadPerTaskExecutor();

    public AgentOrchestrator(AgentSettings settings, AgentToolRegistry tools, AgentModel model, ObjectMapper json) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.tools = Objects.requireNonNull(tools, "tools");
        this.model = Objects.requireNonNull(model, "model");
        this.json = Objects.requireNonNull(json, "json");
    }

    /** Runs one question. Never throws for model/tool failures; those return a FALLBACK outcome. */
    public AgentOutcome ask(TaskStore.Task task, String question, String retrievalQuery, QaMemory memory) {
        return new Run(task, question, retrievalQuery, memory).execute();
    }

    @PreDestroy
    @Override
    public void close() {
        modelCalls.shutdownNow();
    }

    private final class Run {
        private final long started = System.nanoTime();
        private final AgentBudget budget;
        private final String system;
        private final String retrievalQuery;
        private final Set<String> signatures = new HashSet<>();
        private AgentState state;
        private List<AgentFrame> pendingFrames = List.of();
        private boolean repaired;
        private boolean duplicateWarned;

        private Run(TaskStore.Task task, String question, String retrievalQuery, QaMemory memory) {
            this.budget = settings.newBudget();
            this.retrievalQuery = retrievalQuery == null ? "" : retrievalQuery;
            this.system = AgentPrompt.system(tools.tools(), budget.limits().maxPlanRounds());
            var initial = AgentState.initial(task, question,
                    memory == null ? List.of() : memory.recentMessages(),
                    memory == null ? "" : memory.summary(), budget);
            if (memory != null && !memory.previousEvidence().isEmpty()) {
                initial = initial.withEvidence(memory.previousEvidence().stream().map(EvidenceRef::of).toList());
                initial = initial.withCoverage(initial.evidence().stream().map(EvidenceRef::range).toList());
            }
            this.state = initial;
        }

        private AgentOutcome execute() {
            try {
                return loop();
            } catch (ModelFailure failure) {
                return fallback(failure.getMessage());
            } catch (RuntimeException unexpected) {
                log.warn("Agent 执行出现未预期错误", unexpected);
                return fallback("内部错误：" + safe(unexpected.getMessage()));
            }
        }

        private AgentOutcome loop() {
            Attempt lastAttempt = null;
            Decision pending = null;
            while (true) {
                if (budget.deadlineExceeded()) return fallback("超过单题 deadline");
                if (pending == null) {
                    if (!budget.startPlan())
                        return fallback("Plan 轮数已用尽（最多 " + budget.limits().maxPlanRounds() + " 轮）");
                    var frames = pendingFrames;
                    pendingFrames = List.of();
                    var prompt = AgentPrompt.state(state, tools.tools(), retrievalQuery, frames);
                    lastAttempt = attempt(prompt, frames);
                    if (lastAttempt.error() != null) {
                        state = planStep("计划输出不合规：" + lastAttempt.error(), lastAttempt.reply);
                        if (!canRepair())
                            return fallback("计划输出不合规且修复额度已用尽：" + lastAttempt.error());
                        lastAttempt = repair(lastAttempt, lastAttempt.error());
                        if (lastAttempt.error() != null) {
                            state = planStep("格式修复失败：" + lastAttempt.error(), lastAttempt.reply);
                            return fallback("计划输出修复后仍不合规：" + lastAttempt.error());
                        }
                        state = planStep("格式修复成功：" + lastAttempt.decision.summary(), lastAttempt.reply);
                    } else {
                        state = planStep(lastAttempt.decision.summary(), lastAttempt.reply);
                    }
                    pending = lastAttempt.decision;
                }

                var decision = pending;
                pending = null;
                if (decision.finalAnswer != null) {
                    try {
                        return finish(decision);
                    } catch (InvalidPlan invalid) {
                        if (!canRepair())
                            return fallback("最终答案不合规且修复额度已用尽：" + invalid.getMessage());
                        var repairedAttempt = repair(lastAttempt, invalid.getMessage());
                        if (repairedAttempt.error() != null) {
                            state = planStep("最终答案修复失败：" + repairedAttempt.error(), repairedAttempt.reply);
                            return fallback("最终答案修复后仍不合规：" + repairedAttempt.error());
                        }
                        state = planStep("最终答案修复成功：" + repairedAttempt.decision.summary(), repairedAttempt.reply);
                        pending = repairedAttempt.decision;
                        lastAttempt = repairedAttempt;
                        continue;
                    }
                }

                var action = decision.action;
                var tool = tools.find(action.tool).orElse(null);
                if (tool == null) {
                    if (!canRepair())
                        return fallback("未知工具：" + action.tool);
                    var repairedAttempt = repair(lastAttempt, "未知工具：" + action.tool + "，只允许 " + tools.names());
                    if (repairedAttempt.error() != null) {
                        state = planStep("工具名修复失败：" + repairedAttempt.error(), repairedAttempt.reply);
                        return fallback("工具名修复后仍不合规：" + repairedAttempt.error());
                    }
                    state = planStep("工具名修复成功：" + repairedAttempt.decision.summary(), repairedAttempt.reply);
                    pending = repairedAttempt.decision;
                    lastAttempt = repairedAttempt;
                    continue;
                }

                String signature = signature(action.tool, action.args);
                if ("read_frames".equals(action.tool)) {
                    int requested = action.args.get("seqs") instanceof List<?> list ? list.size() : 0;
                    if (!budget.canReadFrames(requested))
                        return fallback("原帧预算已用尽（最多 " + budget.limits().maxFrames() + " 张）");
                }
                if (signatures.contains(signature)) {
                    state = state.withStep(AgentStep.observe(state.steps().size(),
                            "重复调用已忽略：" + action.tool + " " + safe(action.args.toString())
                                    + "；结果与上次相同，请改用其他工具/参数，或直接回答。", 0));
                    if (duplicateWarned || !budget.canPlan())
                        return fallback("重复调用工具：" + action.tool + " " + safe(action.args.toString()));
                    duplicateWarned = true;
                    continue;
                }
                if (!budget.canCallTool())
                    return fallback("工具调用预算已用尽（最多 " + budget.limits().maxToolCalls() + " 次）");

                long toolStart = System.nanoTime();
                AgentToolResult result;
                try {
                    result = tool.execute(new AgentToolCall(state.task().id(), state.task().generation(),
                            state.question(), action.args));
                } catch (RuntimeException invalid) {
                    if (!canRepair())
                        return fallback("工具参数无效且修复额度已用尽：" + safe(invalid.getMessage()));
                    var repairedAttempt = repair(lastAttempt, "工具 " + action.tool + " 参数无效："
                            + safe(invalid.getMessage()) + "；收到的参数为 " + safe(action.args.toString()));
                    if (repairedAttempt.error() != null) {
                        state = planStep("工具参数修复失败：" + repairedAttempt.error(), repairedAttempt.reply);
                        return fallback("工具参数修复后仍不合规：" + repairedAttempt.error());
                    }
                    state = planStep("工具参数修复成功：" + repairedAttempt.decision.summary(), repairedAttempt.reply);
                    pending = repairedAttempt.decision;
                    lastAttempt = repairedAttempt;
                    continue;
                }

                if (!budget.takeToolCall())
                    return fallback("工具调用预算已用尽（最多 " + budget.limits().maxToolCalls() + " 次）");
                if (!result.frames().isEmpty() && !budget.takeFrames(result.frames().size()))
                    return fallback("原帧预算已用尽（最多 " + budget.limits().maxFrames() + " 张）");
                signatures.add(signature);
                long toolElapsed = millis(toolStart);
                state = state.withStep(AgentStep.tool(state.steps().size(), action.tool, action.args,
                        result.summary(), toolElapsed));

                long observeStart = System.nanoTime();
                state = state.withEvidence(result.evidence()).withCoverage(result.coverage());
                pendingFrames = result.frames();
                String observation = result.summary() + "；累计证据 " + state.evidence().size() + " 行，覆盖 "
                        + state.coverage().size() + " 段";
                state = state.withStep(AgentStep.observe(state.steps().size(), observation, millis(observeStart)));
            }
        }

        private Attempt attempt(String prompt, List<AgentFrame> frames) {
            var reply = callModel(prompt, frames);
            try {
                return new Attempt(parse(reply.body), null, reply, frames);
            } catch (InvalidPlan invalid) {
                return new Attempt(null, invalid.getMessage(), reply, frames);
            }
        }

        private Attempt repair(Attempt previous, String error) {
            repaired = true;
            var prompt = AgentPrompt.repair(state, tools.tools(), retrievalQuery, previous.frames,
                    previous.reply.body, error);
            var reply = callModel(prompt, previous.frames);
            try {
                return new Attempt(parse(reply.body), null, reply, previous.frames);
            } catch (InvalidPlan invalid) {
                return new Attempt(null, invalid.getMessage(), reply, previous.frames);
            }
        }

        private boolean canRepair() {
            return !repaired && budget.canCallModel();
        }

        private ModelReply callModel(String prompt, List<AgentFrame> frames) {
            if (!budget.canCallModel()) throw new ModelFailure("模型调用预算已用尽");
            if (budget.deadlineExceeded()) throw new ModelFailure("超过单题 deadline");
            budget.takeModelCall();
            long start = System.nanoTime();
            Future<AgentModel.Reply> future = modelCalls.submit(() -> model.complete(system, prompt, frames));
            try {
                var reply = future.get(Math.max(1, budget.remainingMillis()), TimeUnit.MILLISECONDS);
                if (reply.status() < 200 || reply.status() >= 300)
                    throw new ModelFailure("模型返回 HTTP " + reply.status());
                if (reply.body() == null || reply.body().isBlank())
                    throw new ModelFailure("模型返回空响应");
                return new ModelReply(reply.body(), millis(start), reply.promptTokens(), reply.completionTokens());
            } catch (TimeoutException timeout) {
                future.cancel(true);
                throw new ModelFailure("模型调用超时");
            } catch (InterruptedException interrupted) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new ModelFailure("模型调用被中断");
            } catch (ExecutionException failed) {
                var cause = failed.getCause();
                throw new ModelFailure(cause instanceof AgentModel.Unavailable
                        ? safe(cause.getMessage()) : "模型调用失败", cause);
            }
        }

        private AgentOutcome finish(Decision decision) throws InvalidPlan {
            var finalAnswer = decision.finalAnswer;
            var citations = validateCitations(finalAnswer);
            String answer = citations.isEmpty() ? INSUFFICIENT : finalAnswer.answer;
            state = state.withStep(AgentStep.completed(state.steps().size(), "回答完成", 0, null, null));
            var trace = AgentTrace.of(AgentStatus.SUCCEEDED, budget, state.steps(), millis(started));
            return AgentOutcome.succeeded(answer, citations, finalAnswer.gaps, trace);
        }

        private List<EvidenceRef> validateCitations(Final finalAnswer) throws InvalidPlan {
            var inline = new LinkedHashSet<Integer>();
            var matcher = CITATION.matcher(finalAnswer.answer);
            while (matcher.find()) {
                try {
                    inline.add(Integer.valueOf(matcher.group(1)));
                } catch (NumberFormatException overflow) {
                    throw new InvalidPlan("正文引用序号超出范围");
                }
            }
            var cited = new LinkedHashSet<>(finalAnswer.citations);
            if (!inline.equals(cited))
                throw new InvalidPlan("正文 [#n] 与 citations 不一致：正文 " + inline + "，数组 " + cited);
            var evidence = new LinkedHashMap<Integer, EvidenceRef>();
            for (var ref : state.evidence()) evidence.putIfAbsent(ref.seq(), ref);
            var missing = cited.stream().filter(seq -> !evidence.containsKey(seq)).toList();
            if (!missing.isEmpty()) throw new InvalidPlan("citations 包含尚未返回的行号：" + missing);
            return cited.stream().map(evidence::get).toList();
        }

        private AgentState planStep(String summary, ModelReply reply) {
            return state.withStep(AgentStep.plan(state.steps().size(), safe(summary), reply.elapsedMs,
                    reply.promptTokens, reply.completionTokens));
        }

        private AgentOutcome fallback(String reason) {
            String message = safe(reason);
            log.info("Agent 回退 one-shot：{}", message);
            state = state.withStep(AgentStep.fallback(state.steps().size(), message, 0));
            var trace = AgentTrace.of(AgentStatus.FALLBACK, budget, state.steps(), millis(started));
            return AgentOutcome.fallback(message, trace);
        }
    }

    private Decision parse(String body) throws InvalidPlan {
        JsonNode root;
        try {
            root = json.readTree(cleanJson(body));
        } catch (Exception malformed) {
            throw new InvalidPlan("输出不是合法 JSON");
        }
        if (root == null || !root.isObject()) throw new InvalidPlan("输出必须是 JSON 对象");
        String thought = optionalText(root, "thought", 500);
        String reflection = optionalText(root, "reflection", 500);
        boolean hasAction = root.hasNonNull("action");
        boolean hasFinal = root.hasNonNull("final");
        if (hasAction == hasFinal) throw new InvalidPlan("action 与 final 必须二选一");
        if (hasAction) {
            JsonNode action = root.get("action");
            if (!action.isObject()) throw new InvalidPlan("action 必须是对象");
            String tool = optionalText(action, "tool", 64);
            if (tool.isBlank()) throw new InvalidPlan("action.tool 不能为空");
            Map<String, Object> args = Map.of();
            if (action.has("args") && !action.get("args").isNull()) {
                if (!action.get("args").isObject()) throw new InvalidPlan("action.args 必须是对象");
                try {
                    args = json.convertValue(action.get("args"), new TypeReference<Map<String, Object>>() {});
                } catch (IllegalArgumentException invalid) {
                    throw new InvalidPlan("action.args 无法解析");
                }
            }
            return new Decision(thought, reflection, new Action(tool, args), null);
        }
        JsonNode finalNode = root.get("final");
        if (!finalNode.isObject()) throw new InvalidPlan("final 必须是对象");
        String answer = requiredText(finalNode, "answer");
        if (answer.length() > 2_000) throw new InvalidPlan("final.answer 最多 2000 字符");
        var citations = intArray(finalNode, "citations");
        var gaps = textArray(finalNode, "gaps");
        return new Decision(thought, reflection, null, new Final(answer, citations, gaps));
    }

    private List<Integer> intArray(JsonNode node, String field) throws InvalidPlan {
        var value = node.get(field);
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) throw new InvalidPlan("final." + field + " 必须是整数数组");
        var result = new LinkedHashSet<Integer>();
        for (var item : value) {
            if (!item.isIntegralNumber() || !item.canConvertToInt() || item.intValue() < 0)
                throw new InvalidPlan("final." + field + " 只能包含非负整数");
            result.add(item.intValue());
        }
        return List.copyOf(result);
    }

    private List<String> textArray(JsonNode node, String field) throws InvalidPlan {
        var value = node.get(field);
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) throw new InvalidPlan("final." + field + " 必须是字符串数组");
        var result = new ArrayList<String>();
        for (var item : value) {
            if (!item.isTextual()) throw new InvalidPlan("final." + field + " 只能包含字符串");
            String text = item.asText().strip();
            if (!text.isEmpty()) result.add(text.length() <= 200 ? text : text.substring(0, 200));
            if (result.size() == 5) break;
        }
        return List.copyOf(result);
    }

    private static String optionalText(JsonNode node, String field, int limit) throws InvalidPlan {
        var value = node.get(field);
        if (value == null || value.isNull()) return "";
        if (!value.isTextual()) throw new InvalidPlan(field + " 必须是字符串");
        String text = value.asText().strip();
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    private static String requiredText(JsonNode node, String field) throws InvalidPlan {
        var value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual())
            throw new InvalidPlan("final." + field + " 必须是非空字符串");
        String text = value.asText().strip();
        if (text.isEmpty()) throw new InvalidPlan("final." + field + " 不能为空");
        return text;
    }

    private static String cleanJson(String body) {
        if (body == null) return "";
        String text = body.strip();
        if (text.startsWith("```")) {
            int newline = text.indexOf('\n');
            if (newline > 0) text = text.substring(newline + 1);
            if (text.endsWith("```")) text = text.substring(0, text.length() - 3);
            text = text.strip();
        }
        if (!text.startsWith("{") && text.contains("{")) {
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (end > start) text = text.substring(start, end + 1);
        }
        return text;
    }

    private String signature(String tool, Map<String, Object> args) {
        try {
            return tool + "|" + json.writeValueAsString(new TreeMap<>(args));
        } catch (Exception unavailable) {
            return tool + "|" + args;
        }
    }

    private static String safe(String text) {
        return text == null ? "" : text.strip();
    }

    private static long millis(long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }

    private record ModelReply(String body, long elapsedMs, Integer promptTokens, Integer completionTokens) {}

    private record Action(String tool, Map<String, Object> args) {
        private Action {
            args = args == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(args));
        }
    }

    private record Final(String answer, List<Integer> citations, List<String> gaps) {
        private Final {
            citations = citations == null ? List.of() : List.copyOf(citations);
            gaps = gaps == null ? List.of() : List.copyOf(gaps);
        }
    }

    private record Decision(String thought, String reflection, Action action, Final finalAnswer) {
        private Decision {
            thought = thought == null ? "" : thought;
            reflection = reflection == null ? "" : reflection;
        }

        private String summary() {
            String text = thought;
            if (!reflection.isBlank()) text = text.isBlank() ? "反思：" + reflection : text + "（反思：" + reflection + "）";
            return text.isBlank() ? "（无计划说明）" : text;
        }
    }

    private record Attempt(Decision decision, String error, ModelReply reply, List<AgentFrame> frames) {}

    private static final class ModelFailure extends RuntimeException {
        private ModelFailure(String message) {
            super(message);
        }

        private ModelFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class InvalidPlan extends Exception {
        private InvalidPlan(String message) {
            super(message);
        }
    }
}
