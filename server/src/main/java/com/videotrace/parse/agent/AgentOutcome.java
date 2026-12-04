package com.videotrace.parse.agent;

import java.util.List;
import java.util.Objects;

/**
 * The result of one bounded ReAct run. A failed run still carries a trace so the caller can
 * record why it fell back to the one-shot RAG answer.
 */
public record AgentOutcome(AgentStatus status, String answer, List<EvidenceRef> citations,
                           List<String> gaps, String reason, AgentTrace trace) {
    public AgentOutcome {
        status = Objects.requireNonNull(status, "status");
        answer = answer == null ? "" : answer;
        citations = citations == null ? List.of() : List.copyOf(citations);
        gaps = gaps == null ? List.of() : List.copyOf(gaps);
        reason = reason == null ? "" : reason;
        trace = Objects.requireNonNull(trace, "trace");
    }

    public boolean succeeded() {
        return status == AgentStatus.SUCCEEDED;
    }

    public static AgentOutcome succeeded(String answer, List<EvidenceRef> citations, List<String> gaps,
                                         AgentTrace trace) {
        return new AgentOutcome(AgentStatus.SUCCEEDED, answer, citations, gaps, "", trace);
    }

    public static AgentOutcome fallback(String reason, AgentTrace trace) {
        return new AgentOutcome(AgentStatus.FALLBACK, "", List.of(), List.of(), reason, trace);
    }
}
