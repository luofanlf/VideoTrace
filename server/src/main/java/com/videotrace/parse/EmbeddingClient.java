package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class EmbeddingClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final IndexSettings settings;
    private final ObjectMapper json;
    private final ParseLimits limits;

    EmbeddingClient(IndexSettings settings, ObjectMapper json, ParseLimits limits) {
        this.settings = settings;
        this.json = json;
        this.limits = limits;
    }

    List<List<Double>> embed(List<String> inputs, boolean online) throws IOException, InterruptedException {
        if (inputs.isEmpty()) return List.of();
        if (inputs.size() > settings.batchSize) throw new IllegalArgumentException("向量批次过大");
        var request = HttpRequest.newBuilder(settings.embeddings).timeout(Duration.ofSeconds(online ? 3 : 30))
                .header("Content-Type", "application/json");
        if (!settings.embeddingKey.isBlank()) request.header("Authorization", "Bearer " + settings.embeddingKey);
        var body = json.writeValueAsString(Map.of("model", settings.model, "input", inputs));
        var call = request.POST(HttpRequest.BodyPublishers.ofString(body)).build();
        int attempts = online ? 1 : 2;
        for (int i = 1; i <= attempts; i++) {
            takeToken(online);
            HttpResponse<String> reply;
            try {
                reply = http.send(call, HttpResponse.BodyHandlers.ofString());
            } catch (IOException unavailable) {
                if (i == attempts) throw unavailable;
                continue;
            }
            if (reply.statusCode() == 200) return decode(json.readTree(reply.body()), inputs.size());
            if (i == attempts || (reply.statusCode() != 429 && reply.statusCode() < 500))
                throw new IOException("向量服务返回 HTTP " + reply.statusCode());
            Thread.sleep(250);
        }
        throw new IOException("向量服务不可用");
    }

    private void takeToken(boolean online) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(online ? 1 : 10).toNanos();
        for (;;) {
            long wait = limits.embeddingWaitMillis();
            if (wait <= 0) return;
            if (System.nanoTime() + Duration.ofMillis(wait).toNanos() > deadline)
                throw new IOException("向量调用限流");
            Thread.sleep(wait);
        }
    }

    private List<List<Double>> decode(JsonNode response, int expected) throws IOException {
        var rows = response == null ? null : response.get("data");
        if (rows == null || !rows.isArray() || rows.size() != expected) throw new IOException("向量响应条数不匹配");
        var result = new ArrayList<List<Double>>(Collections.nCopies(expected, null));
        for (var row : rows) {
            var position = row.path("index");
            int index = position.asInt(-1);
            if (!position.isIntegralNumber() || index < 0 || index >= expected || result.get(index) != null)
                throw new IOException("向量响应序号无效");
            var vector = row.path("embedding");
            if (!vector.isArray() || vector.size() != settings.dimension) throw new IOException("向量维度不匹配");
            var values = new ArrayList<Double>(settings.dimension);
            double norm = 0;
            for (var value : vector) {
                double coordinate = value.asDouble();
                if (!value.isNumber() || !Double.isFinite(coordinate)) throw new IOException("向量坐标无效");
                values.add(coordinate);
                norm += coordinate * coordinate;
            }
            if (norm == 0 || !Double.isFinite(norm)) throw new IOException("向量长度无效");
            result.set(index, List.copyOf(values));
        }
        return List.copyOf(result);
    }
}
