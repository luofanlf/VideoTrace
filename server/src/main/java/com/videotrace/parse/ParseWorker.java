package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

@Component
public class ParseWorker {
    private final AtomicLong skippedTerminal = new AtomicLong();
    private final TaskStore store;
    private final RedissonClient redis;
    private final VideoParser parser;
    private final ObjectMapper json;
    private final DeepSeekSettings settings;
    private final DeepSeekAsr deepSeekAsr;
    private final OutlineGenerator outline;
    private final IndexSettings indexSettings;

    @org.springframework.beans.factory.annotation.Autowired
    ParseWorker(TaskStore store, RedissonClient redis, VideoParser parser, ObjectMapper json,
                DeepSeekSettings settings, DeepSeekAsr deepSeekAsr, OutlineGenerator outline,
                IndexSettings indexSettings) {
        this.store = store;
        this.redis = redis;
        this.parser = parser;
        this.json = json;
        this.settings = settings;
        this.deepSeekAsr = deepSeekAsr;
        this.outline = outline;
        this.indexSettings = indexSettings;
    }

    public void execute(long taskId) throws Exception {
        TaskStore.Work task = store.work(taskId);
        if (finished(task)) return;
        RLock lock = redis.getLock("videotrace:parse:work:" + task.identifier() + ":" + task.version());
        // The original delivery and the durable outbox both recover an interrupted lock holder.
        // A duplicate delivery never needs to consume a thread waiting behind a long video.
        if (!lock.tryLock()) return;
        try {
            task = store.work(taskId);
            if (finished(task)) return;
            DeepSeekCalls.awaitRetryWindow(store.retryNotBefore(taskId));
            long generation = store.begin(taskId);
            if (generation <= 0) return;
            if (!lock.isHeldByCurrentThread()) throw new IllegalStateException("已失去解析锁，等待重新投递");
            try {
                if (!"timeline".equals(task.pipeline())) {
                    store.fail(taskId, generation, "旧版报告解析任务已移除，请重新解析");
                    return;
                }
                publishTimeline(taskId, generation, task.objectKey());
            } catch (VideoParser.InvalidMediaException | DeepSeekCalls.Rejected error) {
                store.fail(taskId, generation, error.getMessage());
            }
        } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
        }
    }

    private void publishTimeline(long taskId, long generation, String objectKey) throws Exception {
        var source = parser.parse(taskId, generation, objectKey,
                (wav, duration, window) -> deepSeekAsr.transcribe(taskId, generation, window, wav));
        List<TimelineEntry> rows;
        List<VideoChapter> chapters;
        String snapshot;
        try {
            rows = TimelineAssembler.assemble(source.durationSeconds(), source.context(), settings.timelineWindow);
            chapters = outline.generate(taskId, generation, source.durationSeconds(), rows);
            snapshot = json.writeValueAsString(new VideoParser.Timeline(source.durationSeconds(), source.hasAudio(),
                    source.frames(), List.of(), source.transcriptSource(), source.context()));
        } catch (Exception failure) {
            parser.discard(source);
            throw failure;
        }
        if (!store.publishTimeline(taskId, generation, snapshot, source.context(), chapters, rows, indexSettings.version()))
            parser.discard(source);
    }

    public long skippedTerminal() {
        return skippedTerminal.get();
    }

    private boolean finished(TaskStore.Work task) {
        if (task == null) return true;
        if ("SUCCEEDED".equals(task.status()) || "FAILED".equals(task.status())) {
            skippedTerminal.incrementAndGet();
            return true;
        }
        return false;
    }
}
