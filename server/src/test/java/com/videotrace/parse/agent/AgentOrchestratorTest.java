package com.videotrace.parse.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.QaMemory;
import com.videotrace.parse.TaskStore;
import com.videotrace.parse.VideoContext;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentOrchestratorTest {
    private final ObjectMapper json = new ObjectMapper();
    private final TaskStore.Task task = new TaskStore.Task(7, "SUCCEEDED", null,
            "{\"durationSeconds\":120}", 3, 0, null, null, 1, "timeline", true, null, null);
    private final EvidenceRef evidence = new EvidenceRef(7, 10, 20, "第三季度收入增长",
            Set.of(VideoContext.Source.ASR), null);

    @Test void normalTwoRoundRunUsesSearchThenAnswersWithEvidence() {
        var model = new ScriptedModel();
        model.add(action("search", Map.of("query", "收入")));
        model.add(finalAnswer("第三季度收入增长 [#7]。", List.of(7)));
        var tool = new FakeTool(new AgentToolResult("命中 1 行", List.of(evidence),
                List.of(new TimeRange(10, 20)), Map.of()));

        var outcome = run(model, tool, settings(3, 3, 2, 20));

        assertTrue(outcome.succeeded());
        assertEquals("第三季度收入增长 [#7]。", outcome.answer());
        assertEquals(List.of(7), outcome.citations().stream().map(EvidenceRef::seq).toList());
        assertEquals(2, outcome.trace().iterations());
        assertEquals(1, outcome.trace().toolCalls());
        assertEquals(List.of(StepType.PLAN, StepType.TOOL, StepType.OBSERVE, StepType.PLAN, StepType.FINAL),
                outcome.trace().steps().stream().map(AgentStep::type).toList());
        assertEquals(1, tool.calls.size());
        assertTrue(model.prompts.getFirst().contains("第三季度收入增长多少"));
        assertTrue(model.prompts.get(1).contains("[#7"));
        assertTrue(model.systems.getFirst().contains("search"));
        assertTrue(model.systems.getFirst().contains("read_range"));
    }

    @Test void finalWithoutCitationsReturnsTheInsufficientMessage() {
        var model = new ScriptedModel();
        model.add(finalAnswer("没有证据。", List.of()));
        var outcome = run(model, new FakeTool(AgentToolResult.empty("无")), settings(3, 3, 2, 20));

        assertTrue(outcome.succeeded());
        assertEquals("现有材料不足以回答。", outcome.answer());
        assertTrue(outcome.citations().isEmpty());
        assertEquals(1, outcome.trace().iterations());
        assertEquals(0, outcome.trace().toolCalls());
    }

    @Test void previousEvidenceIsUsableWithoutAToolCall() {
        var model = new ScriptedModel();
        model.add(finalAnswer("上一轮的数字是七 [#7]。", List.of(7)));
        var memory = new QaMemory("", List.of(), List.of(
                new com.videotrace.parse.TimelineEntry(7, 10, 20, "数字是七",
                        List.of(new com.videotrace.parse.TimelineSource(VideoContext.Source.ASR, "T7", null)))));
        var outcome = run(model, new FakeTool(AgentToolResult.empty("无")), settings(3, 3, 2, 20), memory);

        assertTrue(outcome.succeeded());
        assertEquals(List.of(7), outcome.citations().stream().map(EvidenceRef::seq).toList());
        assertTrue(model.prompts.getFirst().contains("[#7"));
    }

    @Test void unknownToolIsRepairedOnceThenFallsBack() {
        var model = new ScriptedModel();
        model.add(action("delete", Map.of()));
        model.add(action("delete", Map.of()));
        var tool = new FakeTool(AgentToolResult.empty("无"));

        var outcome = run(model, tool, settings(3, 3, 2, 20));

        assertEquals(AgentStatus.FALLBACK, outcome.trace().status());
        assertTrue(outcome.reason().contains("未知工具"));
        assertEquals(2, model.prompts.size());
        assertTrue(model.prompts.get(1).contains("只允许"));
        assertTrue(tool.calls.isEmpty());
    }

    @Test void malformedJsonCanBeRepairedIntoSomethingUseful() {
        var model = new ScriptedModel();
        model.add("不是 JSON");
        model.add(finalAnswer("现有材料不足以回答。", List.of()));
        var outcome = run(model, new FakeTool(AgentToolResult.empty("无")), settings(3, 3, 2, 20));

        assertTrue(outcome.succeeded());
        assertEquals(1, outcome.trace().iterations());
        assertEquals(2, model.prompts.size());
        assertTrue(model.prompts.get(1).contains("校验失败原因"));
        assertEquals(List.of(StepType.PLAN, StepType.PLAN, StepType.FINAL),
                outcome.trace().steps().stream().map(AgentStep::type).toList());
    }

    @Test void repeatedToolCallGetsOneWarningAndCanRecover() {
        var model = new ScriptedModel();
        model.add(action("search", Map.of("query", "收入")));
        model.add(action("search", Map.of("query", "收入")));
        model.add(finalAnswer("第三季度收入增长 [#7]。", List.of(7)));
        var tool = new FakeTool(new AgentToolResult("命中 1 行", List.of(evidence),
                List.of(new TimeRange(10, 20)), Map.of()));

        var outcome = run(model, tool, settings(3, 3, 2, 20));

        assertTrue(outcome.succeeded());
        assertEquals(List.of(7), outcome.citations().stream().map(EvidenceRef::seq).toList());
        assertEquals(1, tool.calls.size());
        assertEquals(1, outcome.trace().toolCalls());
        assertEquals(3, outcome.trace().iterations());
        assertTrue(outcome.trace().steps().stream().anyMatch(step ->
                step.type() == StepType.OBSERVE && step.summary().contains("重复调用已忽略")));
        assertEquals(List.of(StepType.PLAN, StepType.TOOL, StepType.OBSERVE, StepType.PLAN, StepType.OBSERVE,
                StepType.PLAN, StepType.FINAL), outcome.trace().steps().stream().map(AgentStep::type).toList());
    }

    @Test void aSecondRepeatedToolCallFallsBack() {
        var model = new ScriptedModel();
        model.add(action("search", Map.of("query", "收入")));
        model.add(action("search", Map.of("query", "收入")));
        model.add(action("search", Map.of("query", "收入")));
        var tool = new FakeTool(new AgentToolResult("命中 1 行", List.of(evidence),
                List.of(new TimeRange(10, 20)), Map.of()));

        var outcome = run(model, tool, settings(3, 3, 2, 20));

        assertEquals(AgentStatus.FALLBACK, outcome.trace().status());
        assertTrue(outcome.reason().contains("重复调用"));
        assertEquals(1, tool.calls.size());
        assertEquals(1, outcome.trace().toolCalls());
        assertEquals(3, outcome.trace().iterations());
    }

    @Test void budgetExhaustionFallsBackAfterTheLastAllowedRound() {
        var model = new ScriptedModel();
        model.add(action("search", Map.of("query", "一")));
        model.add(action("search", Map.of("query", "二")));
        var tool = new FakeTool(new AgentToolResult("命中 1 行", List.of(evidence),
                List.of(new TimeRange(10, 20)), Map.of()));

        var outcome = run(model, tool, settings(2, 2, 2, 20));

        assertEquals(AgentStatus.FALLBACK, outcome.trace().status());
        assertTrue(outcome.reason().contains("Plan 轮数"));
        assertEquals(2, model.prompts.size());
        assertEquals(2, tool.calls.size());
        assertEquals(2, outcome.trace().iterations());
    }

    @Test void toolArgumentFailureIsRepairedWithoutChargingAToolCall() {
        var model = new ScriptedModel();
        model.add(action("search", Map.of("query", "收入")));
        model.add(finalAnswer("现有材料不足以回答。", List.of()));
        var tool = new FakeTool(AgentToolResult.empty("无"));
        tool.fail = true;

        var outcome = run(model, tool, settings(3, 3, 2, 20));

        assertTrue(outcome.succeeded());
        assertEquals(0, outcome.trace().toolCalls());
        assertEquals(1, tool.calls.size());
        assertTrue(model.prompts.get(1).contains("参数无效"));
    }

    @Test void invalidFinalCitationIsRepairedWithTheCurrentEvidence() {
        var model = new ScriptedModel();
        model.add(action("search", Map.of("query", "收入")));
        model.add(finalAnswer("收入增长 [#9]。", List.of(9)));
        model.add(finalAnswer("收入增长 [#7]。", List.of(7)));
        var tool = new FakeTool(new AgentToolResult("命中 1 行", List.of(evidence),
                List.of(new TimeRange(10, 20)), Map.of()));

        var outcome = run(model, tool, settings(3, 3, 2, 20));

        assertTrue(outcome.succeeded());
        assertEquals(List.of(7), outcome.citations().stream().map(EvidenceRef::seq).toList());
        assertEquals(3, model.prompts.size());
        assertTrue(model.prompts.get(2).contains("尚未返回"));
    }

    @Test void modelFailureUsesTheOneShotFallbackOutcome() {
        var model = new ScriptedModel();
        model.unavailable = true;
        var outcome = run(model, new FakeTool(AgentToolResult.empty("无")), settings(3, 3, 2, 20));

        assertEquals(AgentStatus.FALLBACK, outcome.trace().status());
        assertTrue(outcome.reason().contains("模型不可用"));
        assertEquals(1, outcome.trace().iterations());
    }

    @Test void deadlineInterruptsABlockingModelCall() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        AgentModel blocking = (system, user) -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new AgentModel.Reply(200, finalAnswer("现有材料不足以回答。", List.of()), 1, 1);
        };
        var orchestrator = new AgentOrchestrator(settings(3, 3, 2, 1),
                new AgentToolRegistry(List.of(new FakeTool(AgentToolResult.empty("无")))), blocking, json);
        try {
            var outcome = orchestrator.ask(task, "问题", "问题", QaMemory.EMPTY);
            assertTrue(started.await(1, TimeUnit.SECONDS));
            assertEquals(AgentStatus.FALLBACK, outcome.trace().status());
            assertTrue(outcome.reason().contains("超时"));
        } finally {
            release.countDown();
            orchestrator.close();
        }
    }

    private AgentOutcome run(ScriptedModel model, FakeTool tool, AgentSettings settings) {
        return run(model, tool, settings, QaMemory.EMPTY);
    }

    private AgentOutcome run(ScriptedModel model, FakeTool tool, AgentSettings settings, QaMemory memory) {
        var orchestrator = new AgentOrchestrator(settings,
                new AgentToolRegistry(List.of(tool)), model, json);
        try {
            return orchestrator.ask(task, "第三季度收入增长多少？", "第三季度收入增长多少？", memory);
        } finally {
            orchestrator.close();
        }
    }

    private AgentSettings settings(int rounds, int toolCalls, int frames, int deadline) {
        return new AgentSettings(true, rounds, toolCalls, frames, deadline);
    }

    private String action(String tool, Map<String, Object> args) {
        try {
            return json.writeValueAsString(Map.of("thought", "先检索",
                    "action", Map.of("tool", tool, "args", args)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String finalAnswer(String answer, List<Integer> citations) {
        try {
            return json.writeValueAsString(Map.of("thought", "证据足够",
                    "final", Map.of("answer", answer, "citations", citations, "gaps", List.of())));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class ScriptedModel implements AgentModel {
        private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
        private final List<String> prompts = new CopyOnWriteArrayList<>();
        private final List<String> systems = new CopyOnWriteArrayList<>();
        private volatile boolean unavailable;

        private void add(String body) {
            replies.add(new Reply(200, body, 10, 2));
        }

        @Override
        public Reply complete(String system, String user) {
            systems.add(system);
            prompts.add(user);
            if (unavailable) throw new Unavailable("模型不可用");
            var reply = replies.poll();
            if (reply == null) throw new IllegalStateException("没有脚本响应");
            return reply;
        }
    }

    private static final class FakeTool implements AgentTool {
        private final AgentToolResult result;
        private final List<AgentToolCall> calls = new CopyOnWriteArrayList<>();
        private volatile boolean fail;

        private FakeTool(AgentToolResult result) {
            this.result = result;
        }

        @Override
        public String name() {
            return "search";
        }

        @Override
        public String description() {
            return "fake search";
        }

        @Override
        public AgentToolResult execute(AgentToolCall call) {
            calls.add(call);
            if (fail) throw new IllegalArgumentException("查询参数无效");
            return result;
        }
    }
}
