package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
class QdrantIndex {
    record Item(long taskId, long generation, String kind, int seq, int chapter,
                double start, double end, String text) {
        String id() {
            String name = "urn:videotrace:" + taskId + ":" + generation + ":" + kind + ":" + seq;
            try {
                var hash = MessageDigest.getInstance("SHA-1");
                // RFC 9562 UUIDv5 using the URL namespace.
                var namespace = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");
                hash.update(ByteBuffer.allocate(16).putLong(namespace.getMostSignificantBits())
                        .putLong(namespace.getLeastSignificantBits()).array());
                byte[] bytes = hash.digest(name.getBytes(StandardCharsets.UTF_8));
                bytes[6] = (byte) ((bytes[6] & 15) | 0x50);
                bytes[8] = (byte) ((bytes[8] & 63) | 0x80);
                var value = ByteBuffer.wrap(bytes);
                return new UUID(value.getLong(), value.getLong()).toString();
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        String hash() { return IndexSettings.hash(text); }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final IndexSettings settings;
    private final ObjectMapper json;

    QdrantIndex(IndexSettings settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    void prepare() throws IOException, InterruptedException {
        var info = request("GET", "", null);
        if (info.statusCode() == 404) {
            var created = request("PUT", "", Map.of("vectors", Map.of("size", settings.dimension, "distance", "Cosine")));
            if (created.statusCode() != 409) result(created);
            info = request("GET", "", null);
        }
        var details = result(info);
        var vectors = details.path("config").path("params").path("vectors");
        if (vectors.path("size").asInt() != settings.dimension ||
                !"Cosine".equalsIgnoreCase(vectors.path("distance").asText()))
            throw new IOException("向量集合配置不匹配");
        var schema = details.path("payload_schema");
        for (var field : Map.of("task_id", "integer", "generation", "integer", "chapter_index", "integer", "kind", "keyword").entrySet()) {
            if (!schema.has(field.getKey()))
                result(request("PUT", "/index?wait=true", Map.of("field_name", field.getKey(), "field_schema", field.getValue())));
        }
    }

    Map<String,String> existingHashes(List<Item> items) throws IOException, InterruptedException {
        var ids = items.stream().map(Item::id).toList();
        var found = result(request("POST", "/points", Map.of("ids", ids, "with_payload", List.of("text_hash"), "with_vector", false)));
        if (!found.isArray()) throw new IOException("向量点读取响应无效");
        var hashes = new HashMap<String,String>();
        for (var point : found) hashes.put(point.path("id").asText(), point.path("payload").path("text_hash").asText());
        return hashes;
    }

    void upsert(List<Item> items, List<List<Double>> vectors) throws IOException, InterruptedException {
        if (items.isEmpty() || items.size() != vectors.size()) throw new IllegalArgumentException("向量条数不匹配");
        var points = new ArrayList<Map<String,Object>>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            var payload = Map.<String,Object>of("task_id", item.taskId, "generation", item.generation, "kind", item.kind,
                    "seq", item.seq, "chapter_index", item.chapter, "start_seconds", item.start, "end_seconds", item.end,
                    "text_hash", item.hash(), "embedding_model", settings.model, "vector_space", settings.vectorSpace());
            points.add(Map.of("id", item.id(), "vector", vectors.get(i), "payload", payload));
        }
        result(request("PUT", "/points?wait=true", Map.of("points", points)));
    }

    List<Integer> search(long taskId, long generation, List<Double> vector, String kind,
                         List<Integer> chapters, int limit) throws IOException, InterruptedException {
        if ((!kind.equals("chapter") && !kind.equals("timeline")) || vector.size() != settings.dimension || limit < 1)
            throw new IllegalArgumentException("检索参数无效");
        var filters = new ArrayList<Map<String,Object>>();
        filters.add(match("task_id", taskId));
        filters.add(match("generation", generation));
        filters.add(match("kind", kind));
        if (!chapters.isEmpty()) filters.add(Map.of("key", "chapter_index", "match", Map.of("any", chapters)));
        var query = new LinkedHashMap<String,Object>();
        query.put("query", vector);
        query.put("filter", Map.of("must", filters));
        query.put("limit", limit);
        query.put("with_payload", List.of("seq"));
        if (kind.equals("chapter")) query.put("score_threshold", settings.chapterThreshold);
        var rows = result(request("POST", "/points/query", query)).path("points");
        if (!rows.isArray()) throw new IOException("向量查询响应无效");
        var result = new ArrayList<Integer>();
        for (var row : rows) {
            var seq = row.path("payload").path("seq");
            if (!seq.isIntegralNumber() || !seq.canConvertToInt() || seq.asInt() < 0) throw new IOException("向量条目序号无效");
            result.add(seq.asInt());
        }
        return List.copyOf(result);
    }

    void deleteOlder(long taskId, long generation) throws IOException, InterruptedException {
        var filters = List.of(match("task_id", taskId), Map.of("key", "generation", "range", Map.of("lt", generation)));
        result(request("POST", "/points/delete?wait=true", Map.of("filter", Map.of("must", filters))));
    }

    void deleteTask(long taskId) throws IOException, InterruptedException {
        // Every embedding space has its own collection. Remove this task from all spaces in our namespace.
        JsonNode collections = result(request("GET", settings.qdrant.resolve("collections"), null)).path("collections");
        if (!collections.isArray()) throw new IOException("向量集合列表无效");
        var owned = Pattern.compile(Pattern.quote(settings.collectionPrefix) + "_[0-9a-f]{16}");
        var filter = Map.of("filter", Map.of("must", List.of(match("task_id", taskId))));
        for (var collection : collections) {
            String name = collection.path("name").asText();
            if (!owned.matcher(name).matches()) continue;
            var target = settings.qdrant.resolve("collections/" + name + "/points/delete?wait=true");
            var response = request("POST", target, filter);
            if (response.statusCode() != 404) result(response);
        }
    }

    private static Map<String,Object> match(String key, Object value) {
        return Map.of("key", key, "match", Map.of("value", value));
    }

    private HttpResponse<String> request(String method, String path, Object payload) throws IOException, InterruptedException {
        return request(method, settings.qdrant.resolve("collections/" + settings.collection + path), payload);
    }

    private HttpResponse<String> request(String method, URI target, Object payload) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(3)).header("Content-Type", "application/json");
        if (!settings.qdrantKey.isBlank()) builder.header("api-key", settings.qdrantKey);
        var body = payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload));
        return http.send(builder.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode result(HttpResponse<String> response) throws IOException {
        if (response.statusCode() / 100 != 2) throw new IOException("向量索引返回 HTTP " + response.statusCode());
        var body = json.readTree(response.body());
        if (body == null || !body.has("result")) throw new IOException("向量索引响应无效");
        return body.get("result");
    }
}
