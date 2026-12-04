package com.videotrace.parse.agent;

import com.videotrace.parse.TimelineEntry;
import com.videotrace.parse.VideoContext;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/** A timeline row that the agent actually returned and may cite. */
public record EvidenceRef(int seq, double startSeconds, double endSeconds, String text,
                          Set<VideoContext.Source> sources, Integer frameIndex) {
    public EvidenceRef {
        if (seq < 0) throw new IllegalArgumentException("证据行号不能为负");
        if (!Double.isFinite(startSeconds) || !Double.isFinite(endSeconds) || startSeconds < 0
                || endSeconds <= startSeconds)
            throw new IllegalArgumentException("证据时间区间无效");
        text = text == null ? "" : text;
        if (sources == null || sources.isEmpty()) throw new IllegalArgumentException("证据至少有一个来源");
        sources = Collections.unmodifiableSet(EnumSet.copyOf(sources));
        if (frameIndex != null && frameIndex < 0) throw new IllegalArgumentException("画面编号不能为负");
        if (sources.contains(VideoContext.Source.FRAME) && frameIndex == null)
            throw new IllegalArgumentException("画面来源必须带画面编号");
    }

    public static EvidenceRef of(TimelineEntry row) {
        Objects.requireNonNull(row, "row");
        var types = EnumSet.noneOf(VideoContext.Source.class);
        Integer frame = null;
        for (var source : row.src()) {
            types.add(source.type());
            // Keep the same first-frame choice as QaService.firstFrame, so a cited frame is the
            // one the one-shot answer would have opened.
            if (frame == null && source.type() == VideoContext.Source.FRAME && source.frameIndex() != null)
                frame = source.frameIndex();
        }
        return new EvidenceRef(row.seq(), row.startSeconds(), row.endSeconds(), row.text(), types, frame);
    }

    public TimeRange range() {
        return new TimeRange(startSeconds, endSeconds);
    }

    public boolean hasFrame() {
        return frameIndex != null;
    }
}
