package com.videotrace.parse.agent;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentBudgetTest {
    @Test void defaultsMatchTheApprovedBudget() {
        var limits = AgentBudget.Limits.defaults();
        assertEquals(3, limits.maxPlanRounds());
        assertEquals(3, limits.maxToolCalls());
        assertEquals(2, limits.maxFrames());
        assertEquals(12, limits.maxEvidenceRows());
        assertEquals(8_000, limits.maxContextChars());
        assertEquals(2_000, limits.maxAnswerChars());
        assertEquals(4, limits.maxModelCalls());
        assertEquals(Duration.ofSeconds(20), limits.deadline());
    }

    @Test void countersStopAtTheirLimits() {
        var budget = new AgentBudget(AgentBudget.Limits.of(2, 1, 1, 20));
        assertTrue(budget.startPlan());
        assertTrue(budget.startPlan());
        assertFalse(budget.startPlan());
        assertEquals(2, budget.snapshot().planRounds());

        assertTrue(budget.takeToolCall());
        assertFalse(budget.takeToolCall());
        assertEquals(1, budget.snapshot().toolCalls());

        assertTrue(budget.takeFrames(1));
        assertFalse(budget.takeFrames(1));
        assertFalse(budget.takeFrames(-1));
        assertEquals(1, budget.snapshot().frames());

        assertTrue(budget.takeModelCall());
        assertTrue(budget.takeModelCall());
        assertTrue(budget.takeModelCall());
        assertFalse(budget.takeModelCall());
        assertEquals(3, budget.snapshot().modelCalls());
    }

    @Test void deadlineStopsAllConsumptionWithoutThrowing() {
        var now = new AtomicLong(1_000_000_000L);
        var budget = new AgentBudget(AgentBudget.Limits.of(3, 3, 2, 20), now::get);
        assertTrue(budget.canPlan());
        assertEquals(20_000, budget.remainingMillis());

        now.addAndGet(Duration.ofSeconds(19).toNanos());
        assertTrue(budget.canPlan());
        assertTrue(budget.takeFrames(2));

        now.addAndGet(Duration.ofSeconds(1).toNanos());
        assertTrue(budget.deadlineExceeded());
        assertEquals(0, budget.remainingMillis());
        assertFalse(budget.startPlan());
        assertFalse(budget.takeToolCall());
        assertFalse(budget.takeModelCall());
        assertEquals(0, budget.snapshot().planRounds());
        assertEquals(0, budget.snapshot().toolCalls());
        assertEquals(0, budget.snapshot().modelCalls());
    }

    @Test void snapshotReportsRemainingAllowances() {
        var budget = new AgentBudget(AgentBudget.Limits.of(3, 3, 2, 20));
        budget.startPlan();
        budget.takeToolCall();
        var snapshot = budget.snapshot();
        assertEquals(2, snapshot.remainingPlanRounds());
        assertEquals(2, snapshot.remainingToolCalls());
        assertEquals(2, snapshot.remainingFrames());
        assertEquals(4, snapshot.remainingModelCalls());
    }

    @Test void invalidLimitsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> AgentBudget.Limits.of(0, 3, 2, 20));
        assertThrows(IllegalArgumentException.class, () -> AgentBudget.Limits.of(11, 3, 2, 20));
        assertThrows(IllegalArgumentException.class, () -> AgentBudget.Limits.of(3, -1, 2, 20));
        assertThrows(IllegalArgumentException.class, () -> AgentBudget.Limits.of(3, 3, 9, 20));
        assertThrows(IllegalArgumentException.class, () -> AgentBudget.Limits.of(3, 3, 2, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new AgentBudget.Limits(3, 3, 2, 12, 8_000, 2_000, 4, Duration.ZERO));
    }
}
