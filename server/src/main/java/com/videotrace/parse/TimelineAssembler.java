package com.videotrace.parse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

class TimelineAssembler {
    private static class Row {
        final double start;
        final double end;
        final List<TimelineSource> sources = new ArrayList<>();
        final List<String> text = new ArrayList<>();
        Row(double start, double end) { this.start = start; this.end = end; }

        void add(VideoContext.Evidence item, Map<Integer,String> descriptions) {
            sources.add(new TimelineSource(item.source(), item.id(), item.frameIndex()));
            String value = item.source() == VideoContext.Source.FRAME
                    ? descriptions.get(item.frameIndex()) : item.text();
            if (value != null && !value.isBlank()) text.add(value.strip());
        }
    }

    static List<TimelineEntry> assemble(double duration, VideoContext context,
                                        Map<Integer,String> descriptions, double window) {
        if (!Double.isFinite(duration) || duration <= 0 || !Double.isFinite(window) || window <= 0)
            throw new IllegalArgumentException("视频或时间轴窗口长度无效");
        var speech = new TreeMap<Double, Row>();
        for (var item : context.evidence()) {
            if (item.source() != VideoContext.Source.ASR) continue;
            double end = Math.min(duration, item.endSeconds());
            if (item.startSeconds() < 0 || end <= item.startSeconds())
                throw new IllegalArgumentException("语音证据时间无效");
            var row = new Row(item.startSeconds(), end);
            row.add(item, descriptions);
            if (speech.putIfAbsent(row.start, row) != null)
                throw new IllegalArgumentException("语音证据时间重复");
        }
        var visuals = new TreeMap<Double, Row>();
        for (var item : context.evidence()) {
            if (item.source() == VideoContext.Source.ASR) continue;
            double time = item.startSeconds();
            if (time < 0 || time > duration) throw new IllegalArgumentException("画面证据时间无效");
            if (time == duration) time = Math.nextDown(duration);
            var previous = speech.floorEntry(time);
            if (previous != null && time < previous.getValue().end) {
                previous.getValue().add(item, descriptions);
                continue;
            }
            var next = speech.higherKey(time);
            double bin = Math.floor(time / window);
            double start = Math.max(previous == null ? 0 : previous.getValue().end, bin * window);
            double end = Math.min(next == null ? duration : next, (bin + 1) * window);
            visuals.computeIfAbsent(start, unused -> new Row(start, end)).add(item, descriptions);
        }
        var combined = new ArrayList<>(speech.values());
        combined.addAll(visuals.values());
        combined.sort(Comparator.comparingDouble(r -> r.start));
        var result = new ArrayList<TimelineEntry>();
        for (var row : combined)
            result.add(new TimelineEntry(result.size(), row.start, row.end, String.join("\n", row.text), row.sources));
        return List.copyOf(result);
    }
}
