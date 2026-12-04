package com.videotrace.parse.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Objects;

/** The bounded investigation trace returned with one timeline answer. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentTrace(AgentStatus status, int iterations, int toolCalls, long elapsedMs,
                         List<AgentStep> steps) {
    public AgentTrace {
        status = Objects.requireNonNull(status, "status");
        if (iterations < 0 || toolCalls < 0 || elapsedMs < 0)
            throw new IllegalArgumentException("trace 计数不能为负");
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    public static AgentTrace of(AgentStatus status, AgentBudget budget, List<AgentStep> steps, long elapsedMs) {
        var snapshot = budget.snapshot();
        return new AgentTrace(status, snapshot.planRounds(), snapshot.toolCalls(), elapsedMs, steps);
    }
}
