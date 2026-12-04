package com.videotrace.parse;

/** D2 L1 policy. L2/L3 are deliberately not implemented yet. */
record ContextCompressionPolicy(boolean enabled, double l1Threshold, double l2Threshold, int l1RowChars) {
    ContextCompressionPolicy {
        if (l1Threshold < 0 || l1Threshold >= l2Threshold || l2Threshold > 1)
            throw new IllegalArgumentException("上下文压缩阈值必须在 0–1 且 l1 < l2");
        if (l1RowChars < 80 || l1RowChars > 400)
            throw new IllegalArgumentException("L1 单行预算应在 80–400 字符");
    }

    static ContextCompressionPolicy disabled() {
        return new ContextCompressionPolicy(false, 0.50, 0.70, 200);
    }

    static ContextCompressionPolicy l1Defaults() {
        return new ContextCompressionPolicy(true, 0.50, 0.70, 200);
    }
}
