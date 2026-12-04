package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

class ReportChatTest {
    @Test void springAiSendsMultimodalJsonAndEachHttpAttemptIsChargedExactlyOnce() throws Exception {
        var json = new ObjectMapper();
        var store = mock(TaskStore.class);
        var limits = mock(ParseLimits.class);
        var received = new AtomicInteger();
        var payload = new AtomicReference<JsonNode>();
        var authorization = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int call = received.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            payload.set(json.readTree(exchange.getRequestBody().readAllBytes()));
            var completion = json.readValue("""
                    {"id":"test","model":"deepseek-flash","created":1,"object":"chat.completion",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"{\\"summary\\":\\"完成\\"}"},"finish_reason":"stop"}]}
                    """, com.fasterxml.jackson.databind.node.ObjectNode.class);
            if (call == 3) completion.putObject("usage").put("prompt_tokens",64).put("completion_tokens",12).put("total_tokens",76);
            byte[] body = json.writeValueAsBytes(call == 1 ? json.createObjectNode().put("error", "busy") : completion);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(call == 1 ? 503 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var gateway = new ReportChat(new DeepSeekSettings("deepseek", "local-contract", uri, "test", 120, 12, 0.4, 2),
                    new DeepSeekCalls(store, limits, json));
            when(store.reserveCall(4, 1, "step")).thenReturn(1, 2);
            when(store.completeCall(eq(4L), eq(1L), eq("step"), anyString())).thenReturn(true);
            var result = gateway.ask(4, 1, "step", "请回复 JSON", "F0 [1 秒]",
                    List.of(new Media(MimeTypeUtils.IMAGE_JPEG, new ByteArrayResource(new byte[]{1, 2}))));
            assertEquals("完成", result.get("summary").textValue());
            assertEquals(2, received.get());
            assertEquals("Bearer local-contract", authorization.get());
            var sent = payload.get();
            assertEquals("json_object", sent.at("/response_format/type").asText());
            assertEquals("disabled", sent.at("/thinking/type").asText());
            assertEquals("deepseek-flash", sent.path("model").asText());
            assertTrue(sent.toString().contains("data:image/jpeg;base64,AQI="));
            verify(limits, times(2)).asrWaitMillis();
            verify(store, times(2)).reserveCall(4, 1, "step");
            verify(store).deferAttempt(eq(4L), eq(1L), any());
            var measured = gateway.askOnce("JSON", "文本", List.of());
            assertEquals(64, measured.promptTokens());
            assertEquals(12, measured.completionTokens());
            var missing = gateway.askOnce("JSON", "文本", List.of());
            assertNull(missing.promptTokens());
            assertNull(missing.completionTokens());
        } finally {
            server.stop(0);
        }
    }
}
