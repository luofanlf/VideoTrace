package com.videotrace.parse;

import java.util.List;

public record TimelineEntry(int seq, double startSeconds, double endSeconds, String text,
                            List<TimelineSource> src) {
    public TimelineEntry {
        src = List.copyOf(src);
        if (seq < 0 || !Double.isFinite(startSeconds) || !Double.isFinite(endSeconds)
                || startSeconds < 0 || endSeconds <= startSeconds || src.isEmpty() || text == null)
            throw new IllegalArgumentException("时间轴行无效");
    }
}
