package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** Each provider call (ASR, outline, QA, agent) has its own durable attempt budget. */
@Component
class DeepSeekCalls {
    static final int MAX_ATTEMPTS = 3;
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
                awaitRetryWindow(notBefore);
                continue;
            }
            long wait = limits.asrWaitMillis();
            if (wait > 0) {
                Thread.sleep(Math.min(wait, 10000));
                continue; // The other branch may have received a longer Retry-After while we waited.
            }
            int attempt = store.reserveCall(taskId, generation, step);
            if (attempt == 0) throw new Rejected("DeepSeek 调用额度已用尽或任务已被接管");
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
                        throw new Rejected("DeepSeek 响应不是有效的 JSON");
                    }
                    if (body == null || !body.isObject()) throw new Rejected("DeepSeek 响应为空或格式无效");
                    if (!store.completeCall(taskId, generation, step, body.toString())) {
                        throw new IllegalStateException("解析任务已被接管");
                    }
                    return body;
                }
                message = "DeepSeek 返回 HTTP " + status;
                if (status != 408 && status != 429 && status < 500) throw new Rejected(message);
                retryAfter = parseRetryAfter(response.retryAfter(), Instant.now());
            }
            if (attempt >= MAX_ATTEMPTS) throw new Rejected(message + "（已尝试 3 次）");
            long delay = (1000L << (attempt - 1)) + ThreadLocalRandom.current().nextLong(251);
            if (retryAfter.compareTo(Duration.ofDays(365)) > 0) throw new Rejected("DeepSeek 返回的重试等待时间过长");
            store.deferAttempt(taskId, generation, Instant.now().plusMillis(Math.max(delay, retryAfter.toMillis())));
        }
    }

    static void awaitRetryWindow(Instant notBefore) throws InterruptedException, RetryLater {
        if (notBefore == null) return;
        long remaining = Duration.between(Instant.now(), notBefore).toMillis();
        // Release scarce decoding threads during long Retry-After windows. The durable deadline
        // is checked before decoding on redelivery, even if a consumer restarted meanwhile.
        if (remaining > 5000) throw new RetryLater();
        if (remaining > 0) Thread.sleep(remaining + 1);
    }

    static Duration parseRetryAfter(String value, Instant now) {
        try {
            long seconds = Long.parseLong(value.trim());
            return Duration.ofSeconds(Math.max(seconds, 0));
        } catch (NumberFormatException ignored) {
            try {
                Instant when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration wait = Duration.between(now, when);
                return wait.isNegative() ? Duration.ZERO : wait;
            } catch (DateTimeParseException invalid) {
                return Duration.ZERO;
            }
        }
    }

    static final class Rejected extends Exception {
        Rejected(String message) { super(message); }
    }

    static final class RetryLater extends Exception {
        RetryLater() { super("等待模型服务重试时间"); }
    }
}
