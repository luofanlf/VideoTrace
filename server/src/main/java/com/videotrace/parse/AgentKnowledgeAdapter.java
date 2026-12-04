package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.agent.AgentFrame;
import com.videotrace.parse.agent.AgentKnowledge;
import com.videotrace.parse.agent.EvidenceRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Adapts the existing timeline stores, hybrid index and outline to the agent's read-only port.
 * Everything is scoped by task ID and parse generation; no tool can read another task.
 */
@Component
class AgentKnowledgeAdapter implements AgentKnowledge {
    private static final Logger log = LoggerFactory.getLogger(AgentKnowledgeAdapter.class);
    private static final int MAX_SEARCH = 8;

    private final TimelineStore timeline;
    private final ChapterStore outlines;
    private final IndexService indexes;
    private final TaskStore tasks;
    private final VideoParser parser;
    private final ObjectMapper json;

    AgentKnowledgeAdapter(TimelineStore timeline, ChapterStore outlines, IndexService indexes,
                          TaskStore tasks, VideoParser parser, ObjectMapper json) {
        this.timeline = timeline;
        this.outlines = outlines;
        this.indexes = indexes;
        this.tasks = tasks;
        this.parser = parser;
        this.json = json;
    }

    @Override
    public List<TimelineEntry> search(long taskId, long generation, String query, List<Integer> chapters, int topK) {
        int limit = Math.max(1, Math.min(topK, MAX_SEARCH));
        var outline = outlines.outline(taskId);
        var scope = chapters == null ? List.<Integer>of() : chapters.stream().distinct().toList();
        if (scope.size() > 2) throw new IllegalArgumentException("search 最多选择 2 章");
        if (!scope.isEmpty()) {
            var valid = outline.stream().map(VideoChapter::index).collect(Collectors.toSet());
            if (!valid.containsAll(scope)) throw new IllegalArgumentException("章节编号超出当前视频范围");
        }

        List<Integer> denseHits = List.of();
        boolean denseOk = false;
        IndexService.State state = null;
        try {
            state = indexes.status(taskId, generation);
        } catch (RuntimeException unavailable) {
            log.warn("任务 {} 索引状态暂不可读", taskId);
        }
        if (state != null && "READY".equals(state.status())) {
            try {
                var vector = indexes.embedQuery(query);
                denseHits = indexes.dense(taskId, generation, vector, "timeline", scope, Math.max(12, limit));
                denseOk = true;
            } catch (Exception unavailable) {
                log.warn("任务 {} 的 Agent 向量检索不可用 ({})", taskId, unavailable.toString());
            }
        }

        List<Integer> bm25Hits = List.of();
        boolean bm25Ok = false;
        try {
            bm25Hits = indexes.bm25(taskId, generation, query, scope, Math.max(12, limit));
            bm25Ok = true;
        } catch (Exception unavailable) {
            log.warn("任务 {} 的 Agent 关键词检索不可用 ({})", taskId, unavailable.toString());
        }
        if (!denseOk && !bm25Ok) throw new IllegalStateException("检索暂时不可用，请稍后重试");

        var ranking = RetrievalService.fuse(denseHits, bm25Hits).stream().limit(limit).toList();
        if (ranking.isEmpty()) return List.of();
        // Keep the core hits, then add their immediate neighbours. The one-shot context builder
        // does the same, and a 30-second row often continues a sentence or names the model that
        // the hit only alludes to.
        var wanted = new java.util.LinkedHashSet<Integer>();
        for (int seq : ranking) {
            wanted.add(seq);
            if (wanted.size() >= 12) break;
        }
        for (int seq : ranking) {
            for (int neighbour : new int[]{seq - 1, seq + 1}) {
                if (wanted.size() >= 12) break;
                if (neighbour >= 0) wanted.add(neighbour);
            }
        }
        var bySeq = timeline.bySeq(taskId, generation, wanted).stream()
                .collect(Collectors.toMap(TimelineEntry::seq, row -> row));
        return wanted.stream().map(bySeq::get).filter(Objects::nonNull)
                .sorted(java.util.Comparator.comparingInt(TimelineEntry::seq)).toList();
    }

    @Override
    public List<TimelineEntry> readRange(long taskId, long generation, double startSeconds, double endSeconds,
                                         int maxRows) {
        int limit = Math.max(1, Math.min(maxRows, 6));
        var rows = timeline.between(taskId, generation, startSeconds, endSeconds);
        return sample(rows, limit);
    }

    @Override
    public List<AgentFrame> readFrames(long taskId, long generation, List<Integer> seqs) {
        if (seqs == null || seqs.isEmpty() || seqs.size() > 2)
            throw new IllegalArgumentException("read_frames 一次只能读取 1–2 行原帧");
        var distinct = seqs.stream().distinct().toList();
        var bySeq = timeline.bySeq(taskId, generation, distinct).stream()
                .collect(Collectors.toMap(TimelineEntry::seq, row -> row));
        var frames = new ArrayList<AgentFrame>();
        for (int seq : distinct) {
            var row = bySeq.get(seq);
            if (row == null) continue;
            Integer frameIndex = row.src().stream()
                    .filter(source -> source.type() == VideoContext.Source.FRAME && source.frameIndex() != null)
                    .map(TimelineSource::frameIndex).findFirst().orElse(null);
            if (frameIndex == null) continue;
            try {
                String key = tasks.frameObjectKey(taskId, frameIndex);
                if (key == null) continue;
                try (var stream = parser.openFrame(key)) {
                    byte[] bytes = stream.readNBytes(512 * 1024 + 1);
                    if (bytes.length == 0 || bytes.length > 512 * 1024) continue;
                    frames.add(new AgentFrame(EvidenceRef.of(row), bytes));
                }
            } catch (Exception unavailable) {
                log.warn("任务 {} 的原帧 {} 暂不可读", taskId, frameIndex);
            }
            if (frames.size() == 2) break;
        }
        if (frames.isEmpty()) throw new IllegalArgumentException("所选行没有可读取的原帧");
        return List.copyOf(frames);
    }

    @Override
    public List<VideoChapter> outline(long taskId) {
        return outlines.outline(taskId);
    }

    @Override
    public VideoChapter chapter(long taskId, int index) {
        return outlines.chapter(taskId, index);
    }

    @Override
    public double durationSeconds(long taskId, long generation) {
        var task = tasks.task(taskId);
        if (task != null && task.timeline() != null) {
            try {
                double duration = json.readTree(task.timeline()).path("durationSeconds").asDouble(0);
                if (Double.isFinite(duration) && duration > 0) return duration;
            } catch (Exception ignored) {
                // A published outline also ends at the video duration.
            }
        }
        var outline = outlines.outline(taskId);
        return outline.isEmpty() ? 0 : outline.getLast().endSeconds();
    }

    private static List<TimelineEntry> sample(List<TimelineEntry> rows, int limit) {
        if (rows.size() <= limit) return rows;
        if (limit == 1) return List.of(rows.getFirst());
        var sampled = new ArrayList<TimelineEntry>(limit);
        for (int i = 0; i < limit; i++) {
            int index = (int) Math.round((double) i * (rows.size() - 1) / (limit - 1));
            sampled.add(rows.get(index));
        }
        return List.copyOf(sampled);
    }
}
