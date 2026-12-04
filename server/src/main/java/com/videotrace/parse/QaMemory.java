package com.videotrace.parse;

import java.util.List;

public record QaMemory(String summary, List<Message> recentMessages, List<TimelineEntry> previousEvidence) {
    public static final QaMemory EMPTY = new QaMemory("", List.of(), List.of());
    public record Message(String role, String content) {}

    public QaMemory {
        summary = summary == null ? "" : summary;
        recentMessages = List.copyOf(recentMessages);
        previousEvidence = List.copyOf(previousEvidence);
    }
}
