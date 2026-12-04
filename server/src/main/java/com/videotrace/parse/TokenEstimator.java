package com.videotrace.parse;

/**
 * Conservative, dependency-free token estimate for context observation.
 *
 * <p>It is deliberately not used to make compression decisions in D0. The estimate is calibrated
 * against provider {@code usage.prompt_tokens} before a token budget is enforced.
 */
final class TokenEstimator {
    // D0 calibration on 57 single-call, frame-free prompts from task 155. It is rechecked in D5.
    static final int PROMPT_OVERHEAD_TOKENS = 260;
    static final double PROMPT_SCALE = 0.72;

    private TokenEstimator() {}

    static int estimatePrompt(String text) {
        return (int) Math.round(PROMPT_OVERHEAD_TOKENS + PROMPT_SCALE * estimate(text));
    }

    static int estimate(String text) {
        if (text == null || text.isEmpty()) return 0;
        int ascii = 0;
        int nonAscii = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (codePoint < 0x80) ascii++;
            else nonAscii++;
            i += Character.charCount(codePoint);
        }
        // ASCII prose/JSON averages roughly four characters per token; CJK is counted conservatively
        // as one token per code point until the provider calibration is available.
        return (ascii + 3) / 4 + nonAscii;
    }
}
