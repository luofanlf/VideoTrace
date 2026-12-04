package com.videotrace.parse.agent;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Per-question budget for the bounded ReAct loop.
 *
 * <p>The orchestrator owns this object: a tool never advances a counter directly. All
 * {@code start*} / {@code take*} methods return {@code false} once the corresponding limit is
 * reached, which lets the loop stop with a fallback instead of throwing.
 */
public final class AgentBudget {
    public static final int DEFAULT_MAX_PLAN_ROUNDS = 3;
    public static final int DEFAULT_MAX_TOOL_CALLS = 3;
    public static final int DEFAULT_MAX_FRAMES = 2;
    public static final int DEFAULT_MAX_EVIDENCE_ROWS = 12;
    public static final int DEFAULT_MAX_CONTEXT_CHARS = 8_000;
    public static final int DEFAULT_MAX_ANSWER_CHARS = 2_000;
    public static final int DEFAULT_MAX_MODEL_CALLS = 4;
    public static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(20);

    /** The immutable limits of one question. */
    public record Limits(int maxPlanRounds, int maxToolCalls, int maxFrames, int maxEvidenceRows,
                         int maxContextChars, int maxAnswerChars, int maxModelCalls, Duration deadline) {
        public Limits {
            if (maxPlanRounds < 1 || maxPlanRounds > 10)
                throw new IllegalArgumentException("Agent 最大轮数应在 1–10");
            if (maxToolCalls < 0 || maxToolCalls > 10)
                throw new IllegalArgumentException("Agent 最大工具调用数应在 0–10");
            if (maxFrames < 0 || maxFrames > 8)
                throw new IllegalArgumentException("Agent 最大原帧数应在 0–8");
            if (maxEvidenceRows < 1 || maxEvidenceRows > 24)
                throw new IllegalArgumentException("Agent 最大证据行数应在 1–24");
            if (maxContextChars < 1_000 || maxContextChars > 32_000)
                throw new IllegalArgumentException("Agent 上下文预算应在 1000–32000 字符");
            if (maxAnswerChars < 1 || maxAnswerChars > 8_000)
                throw new IllegalArgumentException("Agent 答案预算应在 1–8000 字符");
            if (maxModelCalls < 1 || maxModelCalls > 12)
                throw new IllegalArgumentException("Agent 最大模型调用数应在 1–12");
            Objects.requireNonNull(deadline, "deadline");
            if (deadline.isNegative() || deadline.isZero() || deadline.toSeconds() > 300)
                throw new IllegalArgumentException("Agent deadline 应在 1–300 秒");
        }

        public static Limits defaults() {
            return new Limits(DEFAULT_MAX_PLAN_ROUNDS, DEFAULT_MAX_TOOL_CALLS, DEFAULT_MAX_FRAMES,
                    DEFAULT_MAX_EVIDENCE_ROWS, DEFAULT_MAX_CONTEXT_CHARS, DEFAULT_MAX_ANSWER_CHARS,
                    DEFAULT_MAX_MODEL_CALLS, DEFAULT_DEADLINE);
        }

        /**
         * Builds limits from the five switch properties. The format-repair call is the only model
         * call allowed outside a Plan round, so the model budget follows the round count.
         */
        public static Limits of(int maxPlanRounds, int maxToolCalls, int maxFrames, int deadlineSeconds) {
            return new Limits(maxPlanRounds, maxToolCalls, maxFrames, DEFAULT_MAX_EVIDENCE_ROWS,
                    DEFAULT_MAX_CONTEXT_CHARS, DEFAULT_MAX_ANSWER_CHARS, maxPlanRounds + 1,
                    Duration.ofSeconds(deadlineSeconds));
        }
    }

    /** Counters and remaining allowances at one point in time. */
    public record Snapshot(int planRounds, int toolCalls, int frames, int modelCalls,
                           int remainingPlanRounds, int remainingToolCalls, int remainingFrames,
                           int remainingModelCalls, long remainingMillis) {}

    private final Limits limits;
    private final LongSupplier clock;
    private final long deadlineNanos;
    private int planRounds;
    private int toolCalls;
    private int frames;
    private int modelCalls;

    public AgentBudget(Limits limits) {
        this(limits, System::nanoTime);
    }

    AgentBudget(Limits limits, LongSupplier clock) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.deadlineNanos = clock.getAsLong() + limits.deadline().toNanos();
    }

    public Limits limits() { return limits; }

    public boolean canPlan() {
        return planRounds < limits.maxPlanRounds() && !deadlineExceeded();
    }

    public boolean startPlan() {
        if (!canPlan()) return false;
        planRounds++;
        return true;
    }

    public boolean canCallTool() {
        return toolCalls < limits.maxToolCalls() && !deadlineExceeded();
    }

    public boolean takeToolCall() {
        if (!canCallTool()) return false;
        toolCalls++;
        return true;
    }

    public boolean canReadFrames(int count) {
        return count >= 0 && count <= limits.maxFrames() - frames && !deadlineExceeded();
    }

    public boolean takeFrames(int count) {
        if (!canReadFrames(count)) return false;
        frames += count;
        return true;
    }

    public boolean canCallModel() {
        return modelCalls < limits.maxModelCalls() && !deadlineExceeded();
    }

    public boolean takeModelCall() {
        if (!canCallModel()) return false;
        modelCalls++;
        return true;
    }

    public boolean deadlineExceeded() {
        return clock.getAsLong() - deadlineNanos >= 0;
    }

    public long remainingMillis() {
        return Math.max(0, (deadlineNanos - clock.getAsLong()) / 1_000_000L);
    }

    public Snapshot snapshot() {
        return new Snapshot(planRounds, toolCalls, frames, modelCalls,
                limits.maxPlanRounds() - planRounds, limits.maxToolCalls() - toolCalls,
                limits.maxFrames() - frames, limits.maxModelCalls() - modelCalls, remainingMillis());
    }
}
