package com.videotrace.parse;

import com.videotrace.parse.agent.AgentModel;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentModelAdapterTest {
    private final DeepSeekChat chat = mock(DeepSeekChat.class);
    private final ParseLimits limits = mock(ParseLimits.class);
    private final AgentModelAdapter adapter = new AgentModelAdapter(chat, limits);

    @Test void passesThroughTheJsonBodyAndTokenUsage() throws Exception {
        when(limits.qaWaitMillis()).thenReturn(0L);
        when(chat.askOnce("system", "user", List.of())).thenReturn(
                new DeepSeekCalls.Reply(200, "{\"ok\":true}", "", 12, 3));

        var reply = adapter.complete("system", "user");

        assertEquals(200, reply.status());
        assertEquals("{\"ok\":true}", reply.body());
        assertEquals(12, reply.promptTokens());
        assertEquals(3, reply.completionTokens());
        verify(chat).askOnce("system", "user", List.of());
    }

    @Test void nonSuccessfulResponseBecomesUnavailable() throws Exception {
        when(limits.qaWaitMillis()).thenReturn(0L);
        when(chat.askOnce(anyString(), anyString(), anyList())).thenReturn(
                new DeepSeekCalls.Reply(429, "", ""));

        var error = assertThrows(AgentModel.Unavailable.class, () -> adapter.complete("s", "u"));
        assertTrue(error.getMessage().contains("429"));
    }

    @Test void anExcessiveAdmissionWaitDoesNotBlockTheAgent() {
        when(limits.qaWaitMillis()).thenReturn(5_000L);
        var error = assertThrows(AgentModel.Unavailable.class, () -> adapter.complete("s", "u"));
        assertTrue(error.getMessage().contains("频繁"));
        verifyNoInteractions(chat);
    }

    @Test void connectionFailureBecomesUnavailable() throws Exception {
        when(limits.qaWaitMillis()).thenReturn(0L);
        when(chat.askOnce(anyString(), anyString(), anyList())).thenThrow(new IOException("offline"));

        assertThrows(AgentModel.Unavailable.class, () -> adapter.complete("s", "u"));
    }
}
