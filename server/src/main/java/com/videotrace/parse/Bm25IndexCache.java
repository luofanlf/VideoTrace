package com.videotrace.parse;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.springframework.stereotype.Component;

@Component
class Bm25IndexCache {
    private record Key(long task, long generation) {}
    private record Entry(LuceneBm25Index index, List<VideoChapter> chapters) {}
    private final LinkedHashMap<Key,Entry> entries = new LinkedHashMap<>();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final IndexSettings settings;
    private final TimelineStore timeline;
    private final ChapterStore chapters;

    Bm25IndexCache(IndexSettings settings, TimelineStore timeline, ChapterStore chapters) {
        this.settings = settings;
        this.timeline = timeline;
        this.chapters = chapters;
    }

    void warm(long task, long generation) throws IOException {
        var key = new Key(task, generation);
        lock.writeLock().lock();
        try {
            if (entries.containsKey(key)) return;
            var outline = chapters.outline(task);
            var rows = timeline.all(task, generation).stream().map(row -> new LuceneBm25Index.Row(row.seq(),
                    chapterOf(row, outline), row.startSeconds(), row.endSeconds(), row.text())).toList();
            var index = new LuceneBm25Index(rows, settings.k1, settings.b);
            entries.put(key, new Entry(index, outline));
            if (entries.size() > 32) entries.pollFirstEntry().getValue().index.close();
        } finally { lock.writeLock().unlock(); }
    }

    static int chapterOf(TimelineEntry row, List<VideoChapter> chapters) {
        return chapters.stream().filter(ch -> ch.startSeconds() <= row.startSeconds() && row.startSeconds() < ch.endSeconds())
                .mapToInt(VideoChapter::index).findFirst().orElseThrow(() -> new IllegalArgumentException("时间轴位于章节范围之外"));
    }

    List<Integer> search(long task, long generation, String question, List<Integer> scope, int limit) throws Exception {
        var key = new Key(task, generation);
        for (;;) {
            lock.readLock().lock();
            try {
                var entry = entries.get(key);
                if (entry != null) return entry.index.search(question, scope, entry.chapters, limit);
            } finally { lock.readLock().unlock(); }
            warm(task, generation);
        }
    }

    List<Long> cachedTasks() {
        lock.readLock().lock();
        try { return entries.keySet().stream().map(Key::task).distinct().toList(); }
        finally { lock.readLock().unlock(); }
    }

    void evict(long task) throws IOException {
        lock.writeLock().lock();
        try {
            var iterator = entries.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (entry.getKey().task != task) continue;
                entry.getValue().index.close();
                iterator.remove();
            }
        } finally { lock.writeLock().unlock(); }
    }

    @PreDestroy
    void close() throws IOException {
        lock.writeLock().lock();
        try {
            for (var entry : entries.values()) entry.index.close();
            entries.clear();
        } finally { lock.writeLock().unlock(); }
    }
}
