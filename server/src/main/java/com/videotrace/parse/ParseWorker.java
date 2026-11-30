package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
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
    private final TranscriptionClient asr;
    private final ObjectMapper json;
    private final DeepSeekSettings settings;
    private final DeepSeekAsr deepSeekAsr;
    private final DeepSeekOcr ocr;
    private final DeepSeekReports reports;

    private final OutlineGenerator outline;
    private final IndexSettings indexSettings;

    @org.springframework.beans.factory.annotation.Autowired
    ParseWorker(TaskStore store, RedissonClient redis, VideoParser parser,
                TranscriptionClient asr, ObjectMapper json, DeepSeekSettings settings, DeepSeekAsr deepSeekAsr,
                DeepSeekOcr ocr, DeepSeekReports reports, OutlineGenerator outline, IndexSettings indexSettings) {
        this.outline = outline;
        this.indexSettings = indexSettings;
        this.store = store;
        this.redis = redis;
        this.parser = parser;
        this.asr = asr;
        this.json = json;
        this.settings = settings;
        this.deepSeekAsr = deepSeekAsr;
        this.ocr = ocr;
        this.reports = reports;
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
            TranscriptionClient.awaitRetryWindow(store.retryNotBefore(taskId));
            long generation = store.begin(taskId);
            if (generation <= 0) return;
            if (!lock.isHeldByCurrentThread()) throw new IllegalStateException("已失去解析锁，等待重新投递");
            try {
                if (!settings.deepSeek() && task.attempts() >= TranscriptionClient.MAX_ATTEMPTS) {
                    throw new TranscriptionClient.Rejected("转写重试额度已用尽");
                }
                if ("timeline".equals(task.pipeline())) {
                    publishTimeline(taskId,generation,task.objectKey());
                } else if (settings.deepSeek()) {
                    publishChapters(taskId, generation, task.objectKey());
                } else {
                    var result = parser.parse(taskId, generation, task.objectKey(),
                            (wav, duration) -> asr.transcribe(taskId, generation, wav));
                    if (!store.succeed(taskId, generation, json.writeValueAsString(result))) parser.discard(result);
                }
            } catch (VideoParser.InvalidMediaException | TranscriptionClient.Rejected error) {
                store.fail(taskId, generation, error.getMessage());
            }
        } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
        }
    }

    private void publishTimeline(long taskId, long generation, String objectKey) throws Exception {
        var source = parser.parse(taskId, generation, objectKey,
                (wav, duration, window) -> deepSeekAsr.transcribe(taskId, generation, window, wav),
                frames -> java.util.List.of());
        java.util.List<TimelineEntry> rows;
        java.util.List<VideoChapter> chapters;
        String snapshot;
        try {
            rows = TimelineAssembler.assemble(source.durationSeconds(), source.context(), java.util.Map.of(), settings.timelineWindow);
            chapters = outline.generate(taskId, generation, source.durationSeconds(), rows);
            snapshot = json.writeValueAsString(new VideoParser.Timeline(source.durationSeconds(), source.hasAudio(),
                    source.frames(), java.util.List.of(), source.transcriptSource(), null, null));
        } catch (Exception failure) {
            parser.discard(source);
            throw failure;
        }
        if (!store.succeedWithTimeline(taskId, generation, snapshot, source.context(), chapters, rows, indexSettings.version()))
            parser.discard(source);
    }

    private void publishChapters(long taskId, long generation, String objectKey) throws Exception {
        var source = parser.parse(taskId, generation, objectKey,
                (wav, duration, window) -> deepSeekAsr.transcribe(taskId, generation, window, wav),
                frames -> ocr.recognize(taskId, generation, frames));
        var chapters = new ArrayList<VideoChapter>();
        String snapshot;
        try {
            for (var window : parser.windows(source.durationSeconds())) {
                chapters.add(reports.chapter(taskId, generation, window, source, parser));
            }
            var overview = reports.overview(taskId, generation, chapters);
            var metadata = new VideoParser.Timeline(source.durationSeconds(), source.hasAudio(), source.frames(),
                    java.util.List.of(), source.transcriptSource(), overview, null);
            snapshot = json.writeValueAsString(metadata);
        } catch (Exception failure) {
            parser.discard(source);
            throw failure;
        }
        // A transport failure during COMMIT can mean MySQL has already published these JPEG references.
        // Only discard here when the database positively reports that this generation lost the fence.
        if (!store.succeedWithChapters(taskId, generation, snapshot, source.context(), chapters)) {
            parser.discard(source);
        }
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
