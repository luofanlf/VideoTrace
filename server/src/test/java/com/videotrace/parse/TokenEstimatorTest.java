package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;

class TokenEstimatorTest {
    @Test void emptyTextHasNoTokens() {
        assertEquals(0, TokenEstimator.estimate(null));
        assertEquals(0, TokenEstimator.estimate(""));
    }

    @Test void cjkIsCountedPerCodePointAndAsciiIsChunked() {
        assertEquals(4, TokenEstimator.estimate("你好世界"));
        assertEquals(1, TokenEstimator.estimate("abcd"));
        assertEquals(2, TokenEstimator.estimate("abcdefgh"));
    }

    @Test void estimateIsMonotonicAndHandlesSurrogatePairs() {
        int shortText = TokenEstimator.estimate("视频问答");
        int longText = TokenEstimator.estimate("视频问答".repeat(20));
        assertTrue(longText > shortText);
        assertTrue(TokenEstimator.estimate("📷") > 0);
    }

    @Test void promptEstimateAddsOverheadAndUsesTheD0Calibration() {
        assertEquals(TokenEstimator.PROMPT_OVERHEAD_TOKENS + 1,
                TokenEstimator.estimatePrompt("abcd"));
        assertTrue(TokenEstimator.estimatePrompt("abcd") > TokenEstimator.estimate("abcd"));
    }
}
