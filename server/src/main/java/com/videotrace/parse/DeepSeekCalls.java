package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** Each audio clip, OCR batch and report has its own durable attempt budget. */
@Component
class DeepSeekCalls {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final TaskStore store;
    private final ParseLimits limits;
    private final ObjectMapper json;

    DeepSeekCalls(TaskStore store, ParseLimits limits, ObjectMapper json) {
        this.store = store;
        this.limits = limits;
        this.json = json;
    }

    record Reply(int status, String body, String retryAfter, Integer promptTokens, Integer completionTokens) {
        Reply(int status, String body, String retryAfter) { this(status, body, retryAfter, null, null); }
    }

    @FunctionalInterface
    interface Exchange {
        Reply send() throws Exception;
    }

    JsonNode request(long taskId, long generation, String step, Supplier<HttpRequest> factory) throws Exception {
        return execute(taskId, generation, step, () -> {
            var reply = client.send(factory.get(), HttpResponse.BodyHandlers.ofString());
            return new Reply(reply.statusCode(), reply.body(), reply.headers().firstValue("Retry-After").orElse(""));
        });
    }

    JsonNode execute(long taskId, long generation, String step, Exchange exchange) throws Exception {
        String cached = store.cachedCall(taskId, step);
        if (cached != null) return json.readTree(cached);
        while (true) {
            Instant notBefore = store.retryNotBefore(taskId);
            if (notBefore != null && notBefore.isAfter(Instant.now())) {
                TranscriptionClient.awaitRetryWindow(notBefore);
                continue;
            }
            long wait = limits.asrWaitMillis();
            if (wait > 0) {
                Thread.sleep(Math.min(wait, 10000));
                continue; // The other branch may have received a longer Retry-After while we waited.
            }
            int attempt = store.reserveCall(taskId, generation, step);
            if (attempt == 0) throw new TranscriptionClient.Rejected("DeepSeek 调用额度已用尽或任务已被接管");
            Reply response = null;
            try {
                response = exchange.send();
            } catch (IOException unavailable) {
                // The provider may already have received the request. This attempt stays charged.
            }
            Duration retryAfter = Duration.ZERO;
            String message = "连接 DeepSeek 失败";
            if (response != null) {
                int status = response.status();
                if (status >= 200 && status < 300) {
                    JsonNode body;
                    try {
                        body = json.readTree(response.body());
                    } catch (IOException malformed) {
                        throw new TranscriptionClient.Rejected("DeepSeek 响应不是有效的 JSON");
                    }
                    if (body == null || !body.isObject()) throw new TranscriptionClient.Rejected("DeepSeek 响应为空或格式无效");
                    if (!store.completeCall(taskId, generation, step, body.toString())) {
                        throw new IllegalStateException("解析任务已被接管");
                    }
                    return body;
                }
                message = "DeepSeek 返回 HTTP " + status;
                if (status != 408 && status != 429 && status < 500) throw new TranscriptionClient.Rejected(message);
                retryAfter = TranscriptionClient.parseRetryAfter(response.retryAfter(), Instant.now());
            }
            if (attempt >= TranscriptionClient.MAX_ATTEMPTS) throw new TranscriptionClient.Rejected(message + "（已尝试 3 次）");
            long delay = (1000L << (attempt - 1)) + ThreadLocalRandom.current().nextLong(251);
            if (retryAfter.compareTo(Duration.ofDays(365)) > 0) throw new TranscriptionClient.Rejected("DeepSeek 返回的重试等待时间过长");
            store.deferAttempt(taskId, generation, Instant.now().plusMillis(Math.max(delay, retryAfter.toMillis())));
        }
    }
}
