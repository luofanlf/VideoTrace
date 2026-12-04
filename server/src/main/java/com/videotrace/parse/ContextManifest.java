package com.videotrace.parse;

/** D1 section-level context budget snapshot. Compression is not applied yet. */
record ContextManifest(int chars, int estimatedContextTokens, int estimatedPromptTokens, int maxInputTokens,
                       double utilization, CompressionLevel level, int outlineChars, int historyChars,
                       int summaryChars, int previousRows, int currentRows) {
    enum CompressionLevel { NONE, L1, L2, L3 }

    ContextManifest {
        if (chars < 0 || estimatedContextTokens < 0 || estimatedPromptTokens < 0 || maxInputTokens < 1)
            throw new IllegalArgumentException("上下文统计不能为负");
        if (utilization < 0 || level == null)
            throw new IllegalArgumentException("上下文利用率或压缩级别无效");
    }

    ContextManifest withLevel(CompressionLevel next) {
        return new ContextManifest(chars, estimatedContextTokens, estimatedPromptTokens, maxInputTokens,
                utilization, next, outlineChars, historyChars, summaryChars, previousRows, currentRows);
    }
}
