package com.videotrace.parse;

/** D2/D3 compression policy. L3 is deliberately not implemented yet. */
record ContextCompressionPolicy(boolean enabled, double l1Threshold, double l2Threshold, double l3Threshold,
                                int l1RowChars, int l2HistoryChars, int l2SummaryChars) {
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
}
