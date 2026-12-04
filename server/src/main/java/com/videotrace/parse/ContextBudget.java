package com.videotrace.parse;

/** D1 observation budget. It is not yet used to truncate or compact the prompt. */
record ContextBudget(int maxInputTokens) {
    static final int DEFAULT_MAX_INPUT_TOKENS = 16_000;

    ContextBudget {
        if (maxInputTokens < 1_000) throw new IllegalArgumentException("上下文输入预算至少为 1000 token");
    }

    static ContextBudget defaults() {
        return new ContextBudget(DEFAULT_MAX_INPUT_TOKENS);
    }

    double utilization(int estimatedPromptTokens) {
        return Math.max(0.0, (double) estimatedPromptTokens / maxInputTokens);
    }
}
