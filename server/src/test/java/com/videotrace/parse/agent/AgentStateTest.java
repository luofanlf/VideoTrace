package com.videotrace.parse.agent;

import com.videotrace.parse.QaMemory;
import com.videotrace.parse.TaskStore;
import com.videotrace.parse.TimelineEntry;
import com.videotrace.parse.TimelineSource;
import com.videotrace.parse.VideoContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentStateTest {
    private final TaskStore.Task task = new TaskStore.Task(7, "SUCCEEDED", null, null, 3, 0,
            null, null, 12, "timeline", true, null, null);

    private AgentState initial() {
        return AgentState.initial(task, "第三季度收入增长多少？",
                List.of(new QaMemory.Message("USER", "上一轮问题"), new QaMemory.Message("ASSISTANT", "上一轮回答")),
                "会话摘要", new AgentBudget(AgentBudget.Limits.defaults()));
    }

    @Test void initialSnapshotKeepsQuestionHistoryAndEmptyLedgers() {
        var state = initial();
        assertEquals(task, state.task());
        assertEquals("第三季度收入增长多少？", state.question());
        assertEquals(2, state.recentHistory().size());
        assertEquals("会话摘要", state.summary());
        assertTrue(state.evidence().isEmpty());
        assertTrue(state.coverage().isEmpty());
        assertTrue(state.openQuestions().isEmpty());
        assertTrue(state.steps().isEmpty());
        assertEquals(3, state.budget().limits().maxPlanRounds());
    }

    @Test void evidenceIsDeduplicatedBySequenceAndCappedByTheBudget() {
        var state = initial().withEvidence(List.of(ref(7), ref(8), ref(7)));
        assertEquals(List.of(7, 8), state.evidenceSeqs());
        assertTrue(state.hasEvidence(8));
        assertFalse(state.hasEvidence(9));

        var many = java.util.stream.IntStream.range(0, 20).mapToObj(AgentStateTest::ref).toList();
        assertEquals(12, state.withEvidence(many).evidence().size());
    }

    @Test void evidenceOverflowKeepsEarlyAndLateToolRows() {
        var early = java.util.stream.IntStream.range(0, 12).mapToObj(AgentStateTest::ref).toList();
        var later = java.util.stream.IntStream.range(20, 30).mapToObj(AgentStateTest::ref).toList();
        var state = initial().withEvidence(early).withEvidence(later);
        assertEquals(12, state.evidence().size());
        assertTrue(state.hasEvidence(0));
        assertTrue(state.hasEvidence(20));
        assertTrue(state.hasEvidence(29));
    }

    @Test void coverageMergesOverlappingAndAdjacentIntervals() {
        var state = initial().withCoverage(List.of(new TimeRange(10, 20), new TimeRange(30, 40)))
                .withCoverage(List.of(new TimeRange(15, 25), new TimeRange(25, 30)));
        assertEquals(List.of(new TimeRange(10, 40)), state.coverage());
    }

    @Test void stepsAccumulateWithoutMutatingThePreviousSnapshot() {
        var state = initial();
        var planned = state.withStep(AgentStep.plan(0, "先检索", 120, 40, 8));
        assertTrue(state.steps().isEmpty());
        assertEquals(1, planned.steps().size());
        assertEquals(StepType.PLAN, planned.steps().getFirst().type());
        assertEquals("先检索", planned.steps().getFirst().summary());
        assertEquals(40, planned.steps().getFirst().promptTokens());
    }

    @Test void stepArgumentsAreCopiedAndReadOnly() {
        var args = new LinkedHashMap<String, Object>();
        args.put("query", "收入");
        var step = AgentStep.tool(1, "search", args, "命中 4 行", 30);
        args.put("query", "改动后的查询");
        assertEquals("收入", step.args().get("query"));
        assertThrows(UnsupportedOperationException.class, () -> step.args().put("topK", 8));
    }

    @Test void evidenceRefDerivesSourceSetAndFirstFrame() {
        var row = new TimelineEntry(42, 10, 20, "课程原文", List.of(
                new TimelineSource(VideoContext.Source.ASR, "T0", null),
                new TimelineSource(VideoContext.Source.FRAME, "F7", 7),
                new TimelineSource(VideoContext.Source.FRAME, "F5", 5)));
        var ref = EvidenceRef.of(row);
        assertEquals(42, ref.seq());
        assertEquals(Set.of(VideoContext.Source.ASR, VideoContext.Source.FRAME), ref.sources());
        assertEquals(7, ref.frameIndex());
        assertTrue(ref.hasFrame());
        assertEquals(new TimeRange(10, 20), ref.range());
    }

    @Test void frameSourceWithoutAFrameIndexIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new EvidenceRef(1, 0, 5, "画面",
                Set.of(VideoContext.Source.FRAME), null));
        assertThrows(IllegalArgumentException.class, () -> new EvidenceRef(1, 0, 5, "文字",
                Set.of(), null));
        assertThrows(IllegalArgumentException.class, () -> new TimeRange(5, 5));
    }

    private static EvidenceRef ref(int seq) {
        return new EvidenceRef(seq, seq * 10.0, seq * 10.0 + 5, "文本" + seq,
                Set.of(VideoContext.Source.ASR), null);
    }
}
