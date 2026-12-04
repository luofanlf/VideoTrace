package com.videotrace.parse.agent.tools;

import com.videotrace.parse.TimelineEntry;
import com.videotrace.parse.VideoContext;
import com.videotrace.parse.agent.AgentToolCall;
import com.videotrace.parse.agent.EvidenceRef;
import com.videotrace.parse.agent.TimeRange;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Shared argument parsing and row projection for the read-only tools. */
final class AgentToolSupport {
    private AgentToolSupport() {}

    static Set<VideoContext.Source> sources(AgentToolCall call) {
        var values = call.stringListArg("sources");
        if (values.isEmpty()) return Set.of();
        var sources = EnumSet.noneOf(VideoContext.Source.class);
        for (String value : values) {
            switch (value.toUpperCase(Locale.ROOT)) {
                case "ASR" -> sources.add(VideoContext.Source.ASR);
                case "OCR" -> sources.add(VideoContext.Source.OCR);
                case "FRAME" -> sources.add(VideoContext.Source.FRAME);
                default -> throw new IllegalArgumentException("sources 只支持 ASR、OCR、FRAME");
            }
        }
        return sources;
    }

    static List<TimelineEntry> filterSources(List<TimelineEntry> rows, Set<VideoContext.Source> sources) {
        if (sources.isEmpty()) return rows;
        return rows.stream().filter(row -> row.src().stream().anyMatch(source -> sources.contains(source.type()))).toList();
    }

    static List<EvidenceRef> evidence(List<TimelineEntry> rows) {
        var refs = new LinkedHashMap<Integer, EvidenceRef>();
        for (var row : rows) refs.putIfAbsent(row.seq(), EvidenceRef.of(row));
        return List.copyOf(refs.values());
    }

    static List<TimeRange> coverage(List<TimelineEntry> rows) {
        return rows.stream().map(row -> new TimeRange(row.startSeconds(), row.endSeconds())).distinct().toList();
    }

    static String clock(double seconds) {
        long total = Math.max(0, Math.round(seconds));
        return String.format(Locale.ROOT, "%02d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60);
    }

    static String chaptersLabel(List<Integer> chapters) {
        if (chapters.isEmpty()) return "全片";
        return chapters.stream().map(index -> "第" + (index + 1) + "章")
                .collect(java.util.stream.Collectors.joining("、"));
    }
}
