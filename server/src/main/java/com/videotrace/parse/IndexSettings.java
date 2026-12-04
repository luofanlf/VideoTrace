package com.videotrace.parse;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class IndexSettings {
    final URI embeddings;
    final URI qdrant;
    final String model, embeddingKey, qdrantKey, collection, collectionPrefix;
    final int dimension, batchSize;
    final float k1, b;
    final double chapterThreshold;
    private final String vectorSpace;
    private final String version;

    IndexSettings(
            @Value("${videotrace.embedding.base-url:${VT_EMBEDDING_BASE_URL:http://127.0.0.1:11434/v1}}") String embeddingBase,
            @Value("${videotrace.embedding.api-key:${VT_EMBEDDING_API_KEY:}}") String embeddingKey,
            @Value("${videotrace.embedding.model:${VT_EMBEDDING_MODEL:bge-m3}}") String model,
            @Value("${videotrace.embedding.dimension:${VT_EMBEDDING_DIM:1024}}") int dimension,
            @Value("${videotrace.embedding.batch-size:${VT_EMBEDDING_BATCH_SIZE:32}}") int batchSize,
            @Value("${videotrace.qdrant.url:${VT_QDRANT_URL:http://127.0.0.1:16333}}") String qdrantUrl,
            @Value("${videotrace.qdrant.api-key:${VT_QDRANT_API_KEY:}}") String qdrantKey,
            @Value("${videotrace.qdrant.collection:${VT_QDRANT_COLLECTION:videotrace_chunks}}") String collectionPrefix,
            @Value("${videotrace.bm25.k1:${VT_BM25_K1:1.2}}") float k1,
            @Value("${videotrace.bm25.b:${VT_BM25_B:0.75}}") float b,
            @Value("${videotrace.qa.chapter-threshold:${VT_QA_CHAPTER_THRESHOLD:0.40}}") double chapterThreshold,
            @Value("${videotrace.embedding.revision:${VT_EMBEDDING_REVISION:}}") String modelRevision) {
        if (!collectionPrefix.matches("[A-Za-z0-9_-]{1,80}") || model.isBlank()
                || dimension < 1 || batchSize < 1 || batchSize > 256
                || !Float.isFinite(k1) || k1 < 0 || !Float.isFinite(b) || b < 0 || b > 1
                || !Double.isFinite(chapterThreshold) || chapterThreshold < -1 || chapterThreshold > 1)
            throw new IllegalArgumentException("索引配置无效");
        embeddings = endpoint(embeddingBase, embeddingKey).resolve("embeddings");
        qdrant = endpoint(qdrantUrl, qdrantKey);
        this.embeddingKey = embeddingKey;
        this.qdrantKey = qdrantKey;
        this.model = model;
        this.dimension = dimension;
        this.batchSize = batchSize;
        this.k1 = k1;
        this.b = b;
        this.chapterThreshold = chapterThreshold;
        vectorSpace = hash(String.join("\n", "text-strip-1000-codepoints-v1", embeddings.toString(), model, modelRevision, String.valueOf(dimension)));
        version = hash(String.join("\n", "index-v2", vectorSpace,
                qdrant.toString(), collectionPrefix, "cjk", String.valueOf(k1), String.valueOf(b)));
        this.collectionPrefix = collectionPrefix;
        collection = collectionPrefix + "_" + vectorSpace.substring(0, 16);
    }

    private static URI endpoint(String base, String apiKey) {
        URI uri;
        try {
            uri = URI.create(base.replaceAll("/+$", "") + "/");
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("索引服务地址无效");
        }
        String host = uri.getHost();
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())))
            throw new IllegalArgumentException("索引服务地址无效");
        boolean loopback = "localhost".equalsIgnoreCase(host) || host.matches("127\\.([0-9]{1,3}\\.){2}[0-9]{1,3}")
                || "[::1]".equals(host) || "[0:0:0:0:0:0:0:1]".equals(host);
        if (!apiKey.isBlank() && "http".equalsIgnoreCase(uri.getScheme()) && !loopback)
            throw new IllegalArgumentException("带密钥的远程索引服务必须使用 HTTPS");
        return uri;
    }

    String vectorSpace() { return vectorSpace; }
    String version() { return version; }

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
