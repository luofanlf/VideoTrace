package com.videotrace.parse;

import java.util.List;
import java.util.Set;

record QaContext(String text, List<Integer> visibleSeqs, Set<Integer> frameSeqs,
                 List<TimelineEntry> evidenceRows, List<Integer> previousLines, List<Integer> currentLines,
                 ContextStats stats, ContextManifest manifest) {
    QaContext {
        visibleSeqs = List.copyOf(visibleSeqs);
        frameSeqs = Set.copyOf(frameSeqs);
        evidenceRows = List.copyOf(evidenceRows);
        previousLines = List.copyOf(previousLines);
        currentLines = List.copyOf(currentLines);
    }

    QaContext withManifest(ContextManifest next) {
        return new QaContext(text, visibleSeqs, frameSeqs, evidenceRows, previousLines, currentLines, stats, next);
    }
}
