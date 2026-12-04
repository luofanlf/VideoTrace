package com.videotrace.parse.agent;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentSettingsTest {
    @Test void disabledByDefaultAndKeepsApprovedLimits() {
        var settings = new AgentSettings(false, 3, 3, 2, 20);
        assertFalse(settings.enabled());
        assertEquals(3, settings.limits().maxPlanRounds());
        assertEquals(3, settings.limits().maxToolCalls());
        assertEquals(2, settings.limits().maxFrames());
        assertEquals(4, settings.limits().maxModelCalls());
        assertTrue(settings.framesEnabled());
        assertEquals(0, settings.newBudget().snapshot().planRounds());
    }

    @Test void enablesOnlyWhenTheSwitchIsOn() {
        assertTrue(new AgentSettings(true, 2, 1, 0, 10).enabled());
        assertFalse(new AgentSettings(true, 2, 1, 0, 10, false).framesEnabled());
    }

    @Test void rejectsLimitsOutsideTheSupportedRange() {
        assertThrows(IllegalArgumentException.class, () -> new AgentSettings(false, 0, 3, 2, 20));
        assertThrows(IllegalArgumentException.class, () -> new AgentSettings(false, 3, 11, 2, 20));
        assertThrows(IllegalArgumentException.class, () -> new AgentSettings(false, 3, 3, -1, 20));
        assertThrows(IllegalArgumentException.class, () -> new AgentSettings(false, 3, 3, 2, 0));
    }
}
