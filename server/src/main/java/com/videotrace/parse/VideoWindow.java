package com.videotrace.parse;

import java.util.AbstractList;
import java.util.List;
import java.util.Objects;

/** Half-open processing interval on the original video's clock. */
record VideoWindow(int index, double startSeconds, double endSeconds) {
    static List<VideoWindow> plan(double duration, double windowSeconds) {
        if (!Double.isFinite(duration) || duration <= 0 || !Double.isFinite(windowSeconds) || windowSeconds <= 0)
            throw new IllegalArgumentException("视频时长与窗口长度必须是正数");
        double count = Math.ceil(duration / windowSeconds);
        if (count > Integer.MAX_VALUE) throw new IllegalArgumentException("视频窗口数量超出索引范围");
        int estimated = Math.max(1, (int) count);
        int size = estimated > 1 && (estimated - 1d) * windowSeconds >= duration ? estimated - 1 : estimated;
        return new AbstractList<>() {
            @Override public int size() { return size; }
            @Override public VideoWindow get(int index) {
                Objects.checkIndex(index, size);
                double end = index == size - 1 ? duration : (index + 1d) * windowSeconds;
                return new VideoWindow(index, index * windowSeconds, end);
            }
        };
    }
}
