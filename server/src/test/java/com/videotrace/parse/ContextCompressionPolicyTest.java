package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.junit.jupiter.api.Test;

class ContextCompressionPolicyTest {
    @Test void levelsFollowThresholdsWithADeadbandBeforeL3() {
        var policy = ContextCompressionPolicy.l1Defaults();
        assertEquals(ContextManifest.CompressionLevel.NONE, policy.level(0.49));
        assertEquals(ContextManifest.CompressionLevel.L1, policy.level(0.55));
        assertEquals(ContextManifest.CompressionLevel.L2, policy.level(0.75));
        assertEquals(ContextManifest.CompressionLevel.NONE, policy.level(0.84));
        assertEquals(ContextManifest.CompressionLevel.L3, policy.level(0.86));
    }

    @Test void disabledPolicyNeverCompresses() {
        var policy = ContextCompressionPolicy.disabled();
        assertEquals(ContextManifest.CompressionLevel.NONE, policy.level(0.0));
        assertEquals(ContextManifest.CompressionLevel.NONE, policy.level(0.99));
    }

    @Test void invalidThresholdsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new ContextCompressionPolicy(true, 0.7, 0.5, 0.9, 200, 600, 250));
        assertThrows(IllegalArgumentException.class,
                () -> new ContextCompressionPolicy(true, 0.5, 0.7, 0.8, 50, 600, 250));
    }
}
