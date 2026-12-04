package com.videotrace.parse;

/** D2–D4 compression policy with a small deadband before L3 to avoid 85% thrash. */
record ContextCompressionPolicy(boolean enabled, double l1Threshold, double l2Threshold, double l3Threshold,
                                int l1RowChars, int l2HistoryChars, int l2SummaryChars) {
    static final double L2_DEADBAND = 0.02;
    static final int L3_ROW_CHARS = 120;
    static final int L3_HISTORY_CHARS = 300;
    static final int L3_SUMMARY_CHARS = 120;
    static final int L3_OUTLINE_CHARS = 400;
    static final int L3_PREVIOUS_CHARS = 200;
    static final int L3_HARD_ROW_CHARS = 80;
    static final int L3_HARD_HISTORY_CHARS = 160;
    static final int L3_HARD_SUMMARY_CHARS = 80;
    static final int L3_HARD_OUTLINE_CHARS = 200;
    static final int L3_HARD_PREVIOUS_CHARS = 120;

    ContextCompressionPolicy {
        if (l1Threshold < 0 || l1Threshold >= l2Threshold || l2Threshold >= l3Threshold || l3Threshold > 1)
            throw new IllegalArgumentException("上下文压缩阈值必须在 0–1 且 l1 < l2 < l3");
        if (l1RowChars < 80 || l1RowChars > 400)
            throw new IllegalArgumentException("L1 单行预算应在 80–400 字符");
        if (l2HistoryChars < 200 || l2HistoryChars > 1200 || l2SummaryChars < 100 || l2SummaryChars > 500)
            throw new IllegalArgumentException("L2 history/summary 预算超出范围");
    }

    static ContextCompressionPolicy disabled() {
        return new ContextCompressionPolicy(false, 0.50, 0.70, 0.85, 200, 600, 250);
    }

    static ContextCompressionPolicy l1Defaults() {
        return new ContextCompressionPolicy(true, 0.50, 0.70, 0.85, 200, 600, 250);
    }

    ContextManifest.CompressionLevel level(double utilization) {
        if (!enabled || utilization < l1Threshold) return ContextManifest.CompressionLevel.NONE;
        if (utilization < l2Threshold) return ContextManifest.CompressionLevel.L1;
        if (utilization < l3Threshold - L2_DEADBAND) return ContextManifest.CompressionLevel.L2;
        if (utilization < l3Threshold) return ContextManifest.CompressionLevel.NONE;
        return ContextManifest.CompressionLevel.L3;
    }
}
