package com.videotrace.parse.agent;

/** Terminal state of one agent run. RUNNING is reserved for the persisted run row. */
public enum AgentStatus {
    RUNNING,
    SUCCEEDED,
    FALLBACK,
    FAILED
}
