package com.videotrace.parse;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
class IndexService {
    record State(String status, String error) {}
    private static final Logger log = LoggerFactory.getLogger(IndexService.class);
    private static final TypeReference<List<Double>> VECTOR = new TypeReference<>() {};
    private final IndexJobs jobs;
    private final IndexSettings settings;
    private final EmbeddingClient embeddings;
    private final QdrantIndex qdrant;
    private final Bm25IndexCache lexical;
    private final TimelineStore timeline;
    private final ChapterStore chapters;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean discoverHistorical;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("timeline-index").factory());
    private long nextDiscovery;

    IndexService(IndexJobs jobs, IndexSettings settings, EmbeddingClient embeddings, QdrantIndex qdrant,
                 Bm25IndexCache lexical, TimelineStore timeline, ChapterStore chapters,
                 StringRedisTemplate redis, ObjectMapper json, DeepSeekSettings parser) {
        this.jobs = jobs;
        this.settings = settings;
        this.embeddings = embeddings;
        this.qdrant = qdrant;
        this.lexical = lexical;
        this.timeline = timeline;
        this.chapters = chapters;
        this.redis = redis;
        this.json = json;
        discoverHistorical = "timeline".equals(parser.pipeline());
    }

    @PostConstruct void start() {
        worker.scheduleWithFixedDelay(this::poll, 1, 2, TimeUnit.SECONDS);
    }

    @PreDestroy void stop() {
        worker.shutdownNow();
    }

    State status(long task, long generation) { return jobs.status(task, generation); }

    boolean requestReindex(long task, long generation) { return jobs.requeue(task, generation); }

    void poll() {
        try {
            if (discoverHistorical && (nextDiscovery == 0 || System.nanoTime() - nextDiscovery >= 0)) {
                jobs.discover();
                nextDiscovery = System.nanoTime() + Duration.ofMinutes(1).toNanos();
            }
            var job = jobs.claim();
            if (job != null) build(job);
        } catch (Exception failure) {
            log.warn("索引任务轮询失败", failure);
        }
    }

    void build(IndexJobs.Job job) {
        try {
            try { lexical.warm(job.task(), job.generation()); }
            catch (Exception error) { log.warn("任务 {} 关键词索引预热失败", job.task(), error); }
            jobs.renew(job);
            var outline = chapters.outline(job.task());
            var items = new ArrayList<QdrantIndex.Item>();
            for (var ch : outline) {
                var text = ch.title() + "\n" + ch.summary() + "\n" + String.join(" ", ch.keywords());
                items.add(new QdrantIndex.Item(job.task(),job.generation(),"chapter",ch.index(),ch.index(),
                        ch.startSeconds(),ch.endSeconds(),trim(text)));
            }
            for (var row : timeline.all(job.task(), job.generation())) {
                if (row.text().isBlank()) continue;
                items.add(new QdrantIndex.Item(job.task(),job.generation(),"timeline",row.seq(),
                        Bm25IndexCache.chapterOf(row, outline),row.startSeconds(),row.endSeconds(),trim(row.text())));
            }
            qdrant.prepare();
            for (int i = 0; i < items.size(); i += settings.batchSize)
                writeBatch(job, items.subList(i, Math.min(i + settings.batchSize, items.size())));
            if (jobs.finish(job, null)) {
                try { qdrant.deleteOlder(job.task(), job.generation()); }
                catch (Exception unavailable) { log.warn("任务 {} 旧索引清理延后", job.task()); }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); // Lease expiry allows another worker to resume.
        } catch (Exception failure) {
            log.warn("任务 {} 向量索引构建失败", job.task(), failure);
            jobs.finish(job, "向量索引构建失败，请检查向量服务后重试");
        }
    }

    private void writeBatch(IndexJobs.Job job, List<QdrantIndex.Item> batch) throws Exception {
        jobs.renew(job);
        var hashes = qdrant.existingHashes(batch);
        var missing = batch.stream().filter(item -> !item.hash().equals(hashes.get(item.id()))).toList();
        if (missing.isEmpty()) return;
        var texts = missing.stream().map(QdrantIndex.Item::text).distinct().toList();
        var vectors = embeddings.embed(texts, false);
        var byText = new HashMap<String,List<Double>>();
        for (int i = 0; i < texts.size(); i++) byText.put(texts.get(i), vectors.get(i));
        jobs.writeCurrent(job, () -> qdrant.upsert(missing, missing.stream().map(item -> byText.get(item.text())).toList()));
    }

    private static String trim(String text) {
        String plain = text.strip();
        return plain.codePointCount(0, plain.length()) <= 1000 ? plain :
                plain.substring(0, plain.offsetByCodePoints(0, 1000));
    }

    List<Double> embedQuery(String question) throws Exception {
        String key = "videotrace:qa:embedding:" + settings.vectorSpace() + ":" + IndexSettings.hash(question);
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                List<Double> vector = json.readValue(cached, VECTOR);
                if (vector.size() == settings.dimension && vector.stream().allMatch(v -> v != null && Double.isFinite(v))) return vector;
            }
        } catch (Exception ignored) { log.debug("查询向量缓存暂不可读"); }
        var vector = embeddings.embed(List.of(question), true).getFirst();
        try { redis.opsForValue().set(key, json.writeValueAsString(vector), Duration.ofHours(1)); }
        catch (Exception ignored) { log.debug("查询向量缓存暂不可写"); }
        return vector;
    }

    List<Integer> dense(long task, long generation, List<Double> vector, String kind, List<Integer> scope, int limit) throws Exception {
        return qdrant.search(task, generation, vector, kind, scope, limit);
    }

    List<Integer> bm25(long task, long generation, String question, List<Integer> scope, int limit) throws Exception {
        return lexical.search(task, generation, question, scope, limit);
    }
}
