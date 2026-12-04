package com.videotrace.parse.agent;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The structured result of one tool call. {@code evidence} is the only set of rows the model may
 * cite after this call; {@code data} is a compact, JSON-serialisable view used by the prompt and
 * trace. Full database rows never leave the tool layer.
 */
public record AgentToolResult(String summary, List<EvidenceRef> evidence, List<TimeRange> coverage,
                              Map<String, Object> data, List<AgentFrame> frames) {
    public AgentToolResult {
        summary = summary == null ? "" : summary;
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        coverage = coverage == null ? List.of() : List.copyOf(coverage);
        data = data == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(data));
        frames = frames == null ? List.of() : List.copyOf(frames);
    }

    public AgentToolResult(String summary, List<EvidenceRef> evidence, List<TimeRange> coverage,
                           Map<String, Object> data) {
        this(summary, evidence, coverage, data, List.of());
    }

    public static AgentToolResult empty(String summary) {
        return new AgentToolResult(summary, List.of(), List.of(), Map.of());
    }
}
