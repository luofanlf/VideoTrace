package com.videotrace.parse.agent;

/**
 * A read-only tool the model may call. Implementations validate their own arguments and only
 * access the task and generation carried by {@link AgentToolCall}. The orchestrator owns budget
 * accounting and the final citation check.
 */
public interface AgentTool {
    /** Stable name used in the Plan JSON and in the trace. */
    String name();

    /** One-line description rendered in the Plan prompt. */
    String description();

    AgentToolResult execute(AgentToolCall call);
}
