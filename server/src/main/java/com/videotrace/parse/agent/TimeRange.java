package com.videotrace.parse.agent;

/** A half-open interval on the video clock: {@code [startSeconds, endSeconds)}. */
public record TimeRange(double startSeconds, double endSeconds) {
    public TimeRange {
        if (!Double.isFinite(startSeconds) || !Double.isFinite(endSeconds) || startSeconds < 0
                || endSeconds <= startSeconds)
            throw new IllegalArgumentException("时间区间无效");
    }

    public double durationSeconds() {
        return endSeconds - startSeconds;
    }

    public boolean contains(double seconds) {
        return seconds >= startSeconds && seconds < endSeconds;
    }

    public boolean overlaps(TimeRange other) {
        return startSeconds < other.endSeconds && other.startSeconds < endSeconds;
    }
}
