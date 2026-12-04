package com.videotrace.parse.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One persisted step of an agent run. The trace keeps arguments and observations, not the full
 * tool output, so a replay stays small and never exposes database rows the model did not see.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentStep(int index, StepType type, String tool, Map<String, Object> args,
                        String summary, long elapsedMs, Integer promptTokens, Integer completionTokens) {
    public AgentStep {
        if (index < 0) throw new IllegalArgumentException("步骤序号不能为负");
        Objects.requireNonNull(type, "type");
        tool = tool == null ? "" : tool;
        args = args == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(args));
        summary = summary == null ? "" : summary;
        if (elapsedMs < 0) throw new IllegalArgumentException("步骤耗时不能为负");
        if (promptTokens != null && promptTokens < 0) throw new IllegalArgumentException("promptTokens 不能为负");
        if (completionTokens != null && completionTokens < 0) throw new IllegalArgumentException("completionTokens 不能为负");
    }

    public static AgentStep plan(int index, String thought, long elapsedMs, Integer promptTokens,
                                 Integer completionTokens) {
        return new AgentStep(index, StepType.PLAN, "", Map.of(), thought, elapsedMs, promptTokens, completionTokens);
    }

    public static AgentStep tool(int index, String tool, Map<String, Object> args, String summary, long elapsedMs) {
        return new AgentStep(index, StepType.TOOL, tool, args, summary, elapsedMs, null, null);
    }

    public static AgentStep observe(int index, String summary, long elapsedMs) {
        return new AgentStep(index, StepType.OBSERVE, "", Map.of(), summary, elapsedMs, null, null);
    }

    public static AgentStep completed(int index, String summary, long elapsedMs, Integer promptTokens,
                                      Integer completionTokens) {
        return new AgentStep(index, StepType.FINAL, "", Map.of(), summary, elapsedMs, promptTokens, completionTokens);
    }

    public static AgentStep fallback(int index, String reason, long elapsedMs) {
        return new AgentStep(index, StepType.FALLBACK, "", Map.of(), reason, elapsedMs, null, null);
    }
}
