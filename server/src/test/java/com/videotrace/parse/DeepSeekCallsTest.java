package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class DeepSeekCallsTest {
    private final TaskStore store = mock(TaskStore.class);
    private final ParseLimits limits = mock(ParseLimits.class);
    private final DeepSeekCalls client = new DeepSeekCalls(store, limits, new ObjectMapper());
    private final AtomicInteger received = new AtomicInteger();
    private HttpServer server;

    private Supplier<HttpRequest> provider(int status, String body, String retryAfter) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            received.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api");
        return () -> HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.noBody()).build();
    }

    @AfterEach void close() {
        if (server != null) server.stop(0);
    }

    @Test void redeliveryReturnsPreviouslySavedStepWithoutBuildingRequestOrTakingToken() throws Exception {
        var request = provider(200, "{\"text\":\"保存过的转写\"}", null);
        var saved = new AtomicReference<String>();
        when(store.cachedCall(1, "asr-2")).thenAnswer(invocation -> saved.get());
        when(store.reserveCall(1, 1, "asr-2")).thenReturn(1);
        when(store.completeCall(eq(1L), eq(1L), eq("asr-2"), anyString())).thenAnswer(invocation -> {
            saved.set(invocation.getArgument(3));
            return true;
        });
        var first = client.request(1, 1, "asr-2", request);
        var replay = client.request(1, 2, "asr-2", () -> fail("completed step rebuilt its request"));
        assertEquals("保存过的转写", replay.path("text").textValue());
        assertEquals(first, replay);
        assertEquals(1, received.get());
        verify(limits, times(1)).asrWaitMillis();
        verify(store, never()).reserveCall(1, 2, "asr-2");
    }

    @Test void exhaustedStepCannotReachProvider() throws Exception {
        var request = provider(200, "{}", null);
        when(store.reserveCall(2, 4, "outline")).thenReturn(0);
        assertThrows(DeepSeekCalls.Rejected.class, () -> client.request(2, 4, "outline", request));
        assertEquals(0, received.get());
        verify(store, never()).completeCall(anyLong(), anyLong(), anyString(), anyString());
    }

    @Test void siblingBackoffDuringTokenWaitPreventsThePendingCall() throws Exception {
        var request = provider(200, "{}", null);
        when(store.retryNotBefore(1)).thenReturn(null, Instant.now().plusSeconds(60));
        when(limits.asrWaitMillis()).thenReturn(2L);
        assertThrows(DeepSeekCalls.RetryLater.class, () -> client.request(1, 1, "call-0", request));
        assertEquals(0, received.get());
        verify(store, never()).reserveCall(anyLong(), anyLong(), anyString());
    }

    @Test void unauthorizedResponseReportsStatusWithoutEchoingBodyOrRetrying() throws Exception {
        var request = provider(401, "{\"error\":\"user-private-source-material\"}", null);
        when(store.reserveCall(2, 1, "outline")).thenReturn(1);
        var error = assertThrows(DeepSeekCalls.Rejected.class, () -> client.request(2, 1, "outline", request));
        assertTrue(error.getMessage().contains("401"));
        assertFalse(error.getMessage().contains("user-private-source-material"));
        assertEquals(1, received.get());
        verify(store, never()).deferAttempt(anyLong(), anyLong(), any());
    }

    @Test void redeliveryHonorsStoredRetryAfterAndConsumesOnlyRemainingStepAttempt() throws Exception {
        var request = provider(429, "busy", "60");
        var deadline = new AtomicReference<Instant>();
        when(store.retryNotBefore(3)).thenAnswer(invocation -> deadline.get());
        doAnswer(invocation -> {
            deadline.set(invocation.getArgument(2));
            return null;
        }).when(store).deferAttempt(eq(3L), eq(1L), any());
        when(store.reserveCall(3, 1, "asr-0")).thenReturn(2);
        when(store.reserveCall(3, 2, "asr-0")).thenReturn(3);

        Instant before = Instant.now();
        assertThrows(DeepSeekCalls.RetryLater.class, () -> client.request(3, 1, "asr-0", request));
        assertFalse(deadline.get().isBefore(before.plusSeconds(60)));
        assertThrows(DeepSeekCalls.RetryLater.class, () -> client.request(3, 2, "asr-0", request));
        assertEquals(1, received.get());
        verify(store, never()).reserveCall(3, 2, "asr-0");
        verify(limits).asrWaitMillis();

        deadline.set(Instant.EPOCH);
        var error = assertThrows(DeepSeekCalls.Rejected.class, () -> client.request(3, 2, "asr-0", request));
        assertTrue(error.getMessage().contains("429"));
        assertEquals(2, received.get());
        verify(limits, times(2)).asrWaitMillis();
    }

    @Test void parsesRetryAfterSecondsAndHttpDates() {
        assertEquals(java.time.Duration.ofSeconds(10), DeepSeekCalls.parseRetryAfter(
                "Mon, 30 Nov 2026 12:00:10 GMT", Instant.parse("2026-11-30T12:00:00Z")));
        assertEquals(java.time.Duration.ofSeconds(5), DeepSeekCalls.parseRetryAfter("5", Instant.now()));
    }
}
