package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class TranscriptionClient {
    static final int MAX_ATTEMPTS = 3;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final TaskStore store;
    private final ParseLimits limits;
    private final ObjectMapper json;
    private final URI endpoint;

    TranscriptionClient(TaskStore store, ParseLimits limits, ObjectMapper json,
                        @Value("${videotrace.parse.asr-url:http://127.0.0.1:19092/transcribe}") URI endpoint) {
        this.store = store;
        this.limits = limits;
        this.json = json;
        this.endpoint = endpoint;
    }

    List<VideoParser.Segment> transcribe(long taskId, long generation, Path wav) throws Exception {
        while (true) {
            awaitRetryWindow(store.retryNotBefore(taskId));
            long delay;
            while ((delay = limits.asrWaitMillis()) > 0) {
                Thread.sleep(Math.min(delay, 10_000));
            }

            var body = HttpRequest.BodyPublishers.ofFile(wav);
            int attempt = store.reserveAttempt(taskId, generation);
            if (attempt == 0) throw new Rejected("转写重试额度已用尽或任务已被接管");
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "audio/wav")
                    .header("X-Task-Id", Long.toString(taskId))
                    .header("X-Attempt", Integer.toString(attempt))
                    .POST(body).build();

            String error;
            Duration retryAfter = Duration.ZERO;
            try {
                // BodyHandlers.ofByteArray keeps the timeout in force until the small mock reply completes.
                var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
                int status = response.statusCode();
                if (status >= 200 && status < 300) return parseSegments(response.body());
                error = "转写服务返回 HTTP " + status;
                if (status != 408 && status != 429 && status < 500) throw new Rejected(error);
                retryAfter = parseRetryAfter(response.headers().firstValue("Retry-After").orElse(""), Instant.now());
            } catch (IOException networkFailure) {
                error = "转写服务连接或响应失败";
            }
            if (attempt >= MAX_ATTEMPTS) throw new Rejected(error + "（已尝试 3 次）");
            long backoffMs = 1000L * (1L << (attempt - 1)) + ThreadLocalRandom.current().nextLong(251);
            Duration backoff = Duration.ofMillis(backoffMs);
            Duration wait = retryAfter.compareTo(backoff) > 0 ? retryAfter : backoff;
            if (wait.compareTo(Duration.ofDays(365)) > 0) throw new Rejected("转写服务要求的等待时间超过一年");
            store.deferAttempt(taskId, generation, Instant.now().plus(wait));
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

    private List<VideoParser.Segment> parseSegments(byte[] body) throws Rejected {
        try {
            JsonNode root = json.readTree(body);
            if (root == null || !root.path("segments").isArray()) throw new Rejected("模拟转写响应缺少时间轴");
            List<VideoParser.Segment> segments = new ArrayList<>();
            for (JsonNode entry : root.get("segments")) {
                if (!entry.path("startSeconds").isNumber() || !entry.path("endSeconds").isNumber()
                        || !entry.path("text").isTextual()) throw new Rejected("模拟转写片段字段无效");
                double start = entry.get("startSeconds").asDouble();
                double end = entry.get("endSeconds").asDouble();
                if (!Double.isFinite(start) || !Double.isFinite(end) || start < 0 || end < start) {
                    throw new Rejected("模拟转写时间戳无效");
                }
                segments.add(new VideoParser.Segment(start, end, entry.get("text").asText()));
            }
            return List.copyOf(segments);
        } catch (IOException malformed) {
            throw new Rejected("模拟转写返回无效 JSON");
        }
    }

    static final class Rejected extends Exception {
        Rejected(String message) { super(message); }
    }

    static final class RetryLater extends Exception {
        RetryLater() { super("等待转写服务重试时间"); }
    }
}
