package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TranscriptionClientTest {
    @TempDir Path dir;
    private final TaskStore store = mock(TaskStore.class);
    private final ParseLimits limits = mock(ParseLimits.class);
    private final List<Long> requestTimes = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger reserved = new AtomicInteger();
    private final AtomicReference<Instant> earliest = new AtomicReference<>();
    private HttpServer server;
    private Path wav;

    private TranscriptionClient client(String retryAfter, int... codes) throws Exception {
        wav = Files.write(dir.resolve("segment.wav"), "RIFFtest".getBytes(StandardCharsets.US_ASCII));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/transcribe", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int index = requestTimes.size();
            requestTimes.add(System.nanoTime());
            int status = codes[Math.min(index, codes.length - 1)];
            byte[] body = "{\"segments\":[{\"startSeconds\":0,\"endSeconds\":0.3,\"text\":\"模拟\"}]}".getBytes(StandardCharsets.UTF_8);
            if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        when(store.reserveAttempt(17, 1)).thenAnswer(call -> reserved.incrementAndGet());
        when(store.retryNotBefore(17)).thenAnswer(call -> earliest.get());
        doAnswer(call -> { earliest.set(call.getArgument(2)); return null; }).when(store).deferAttempt(eq(17L), eq(1L), any());
        return new TranscriptionClient(store, limits, new ObjectMapper(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/transcribe"));
    }

    @AfterEach void close() {
        if (server != null) server.stop(0);
    }

    @Test void temporaryFailuresBackOffAndChargeAllThreeCalls() throws Exception {
        var client = client(null, 429, 503, 200);
        var segments = client.transcribe(17, 1, wav);
        assertEquals("模拟", segments.getFirst().text());
        assertEquals(3, requestTimes.size());
        assertTrue(Duration.ofNanos(requestTimes.get(1) - requestTimes.get(0)).toMillis() >= 990);
        assertTrue(Duration.ofNanos(requestTimes.get(2) - requestTimes.get(1)).toMillis() >= 1990);
        verify(limits, times(3)).asrWaitMillis();
    }

    @Test void unauthorizedStopsAfterFirstCall() throws Exception {
        var client = client(null, 401);
        assertThrows(TranscriptionClient.Rejected.class, () -> client.transcribe(17, 1, wav));
        verify(limits).asrWaitMillis();
        assertEquals(1, requestTimes.size());
    }

    @Test void persistentFailureConsumesOnlyRemainingBudgetAfterRedelivery() throws Exception {
        var client = client(null, 503);
        reserved.set(1); // A previous consumer already sent one request.
        assertThrows(TranscriptionClient.Rejected.class, () -> client.transcribe(17, 1, wav));
        assertEquals(2, requestTimes.size());
        assertEquals(3, reserved.get());
    }

    @Test void longRetryAfterIsPersistedAndReleasesWorker() throws Exception {
        var client = client("60", 429, 200);
        Instant before = Instant.now();
        assertThrows(TranscriptionClient.RetryLater.class, () -> client.transcribe(17, 1, wav));
        assertTrue(earliest.get().isAfter(before.plusSeconds(59)));
        assertThrows(TranscriptionClient.RetryLater.class, () -> client.transcribe(17, 1, wav));
        assertEquals(1, requestTimes.size());
        assertEquals(Duration.ofSeconds(10), TranscriptionClient.parseRetryAfter(
                "Mon, 30 Nov 2026 12:00:10 GMT", Instant.parse("2026-11-30T12:00:00Z")));
    }
}
