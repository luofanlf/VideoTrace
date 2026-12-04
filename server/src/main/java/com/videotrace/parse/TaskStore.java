package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.upload.MediaMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class TaskStore {
    public record Work(String identifier, String version, String objectKey, String status, int attempts, String pipeline) {
        public Work(String identifier, String version, String objectKey, String status, int attempts) {
            this(identifier, version, objectKey, status, attempts, "legacy");
        }
    }
    public record Task(long id, String status, String error, String timeline, long generation, int attempts,
                Long queueMs, Long elapsedMs, int chapterCount, String pipeline, boolean sourceAvailable,
                Instant sourceExpiresAt, Instant resultsExpireAt) {
        Task(long id, String status, String error, String timeline, long generation, int attempts,
             Long queueMs, Long elapsedMs, int chapterCount, String pipeline) {
            this(id,status,error,timeline,generation,attempts,queueMs,elapsedMs,chapterCount,pipeline,true,null,null);
        }
    }
    record Receipt(long taskId, String status) {}
    static final String LEGACY_OCR_ERROR = "DeepSeek OCR 返回的逐帧文字或画面编号无效";

    private final JdbcTemplate db;
    private final ParseLimits limits;
    private final ChapterStore chapters;
    private final ObjectMapper json;
    private final TimelineStore timeline;

    TaskStore(JdbcTemplate db, ParseLimits limits, ChapterStore chapters, ObjectMapper json, TimelineStore timeline) {
        this.timeline = timeline;
        this.db = db;
        this.limits = limits;
        this.chapters = chapters;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt submit(long mediaId, String version, boolean enqueue) {
        return submit(mediaId, version, enqueue, "legacy");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt submit(long mediaId, String version, boolean enqueue, String pipeline) {
        if (!"legacy".equals(pipeline) && !"timeline".equals(pipeline))
            throw new IllegalArgumentException("解析流水线无效");
        // Lock the existing canonical media row. Concurrent submissions then share one
        // token, one task and one outbox record, including submissions from another JVM.
        var source = source(mediaId, true);
        if (source == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到已上传的文件");
        Receipt existing = lookup(mediaId, version);
        if (existing != null) return existing;
        if (!source.available()) throw sourceGone();
        long wait = limits.submissionWaitMillis();
        if (wait > 0) throw new AdmissionLimited(wait);
        var expired = db.queryForList("SELECT id FROM parse_task WHERE media_id=? AND parse_version=? AND results_expires_at<=NOW(6)",
                Long.class, mediaId, version);
        for (long task : expired) ResultRetention.retireExpired(db, task);
        db.update("INSERT INTO parse_task(media_id,identifier,parse_version,pipeline) VALUES(?,?,?,?)", mediaId, source.identifier(), version,pipeline);
        Receipt receipt = lookup(mediaId, version);
        if (enqueue) db.update("INSERT INTO parse_outbox(task_id) VALUES(?)", receipt.taskId());
        return receipt;
    }

    public Receipt lookup(long mediaId, String version) {
        return db.query("SELECT id,status FROM parse_task WHERE media_id=? AND parse_version=? AND (results_expires_at IS NULL OR results_expires_at>NOW(6))",
                rs -> rs.next() ? new Receipt(rs.getLong(1), rs.getString(2)) : null, mediaId, version);
    }

    private record Source(String identifier, boolean available) {}

    private Source source(long mediaId, boolean lock) {
        return db.query("SELECT m.identifier, (" + MediaMapper.SOURCE_AVAILABLE + ") FROM media_file m WHERE m.id=?"
                        + (lock ? " FOR UPDATE" : ""),
                rs -> rs.next() ? new Source(rs.getString(1), rs.getBoolean(2)) : null, mediaId);
    }

    void requireSourceIfKnown(long mediaId) {
        var source = source(mediaId, false);
        if (source != null && !source.available()) throw sourceGone();
    }

    private static ResponseStatusException sourceGone() {
        return new ResponseStatusException(HttpStatus.GONE, "原视频已过期，请重新上传同一文件再解析");
    }

    private static ResponseStatusException resultsGone() {
        return new ResponseStatusException(HttpStatus.GONE, "解析结果已超过 30 天保留期，请重新上传或解析");
    }

    boolean canResume(long id, String version) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM parse_task WHERE id=? AND parse_version=? AND pipeline='timeline' AND status='FAILED')
                """, Boolean.class, id, version)) || canResumeOcr(id, version);
    }

    boolean canResumeOcr(long id, String version) {
        // OCR batches run in order. Only the last batch can have caused the terminal failure.
        return Boolean.TRUE.equals(db.query("""
                SELECT CAST(SUBSTRING(c.step_name,5) AS UNSIGNED) AS first_frame,c.response_json
                FROM parse_provider_call c JOIN parse_task t ON t.id=c.task_id
                WHERE t.id=? AND t.parse_version=? AND t.status='FAILED' AND t.error_message=?
                    AND c.step_name REGEXP '^ocr-(0|[1-9][0-9]{0,8})$'
                ORDER BY first_frame DESC LIMIT 1
                """, rs -> rs.next() && rs.getString(2) != null
                        && DeepSeekOcr.isLegacySingleFrameCheckpoint(json, rs.getString(2), rs.getInt(1)),
                id, version, LEGACY_OCR_ERROR));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt resumeOcr(long id, String version, boolean configured) {
        record State(String version, String status, String pipeline, boolean expired) {}
        var source = lockTaskSource(id);
        var state = db.query("SELECT parse_version,status,pipeline,results_expires_at<=NOW(6) FROM parse_task WHERE id=? FOR UPDATE",
                rs -> rs.next() ? new State(rs.getString(1), rs.getString(2), rs.getString(3),rs.getBoolean(4)) : null, id);
        if (state == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到解析任务");
        if (state.expired()) throw resultsGone();
        if (!version.equals(state.version())) throw new ResponseStatusException(HttpStatus.CONFLICT, "任务解析版本已变更");
        if (!"FAILED".equals(state.status())) return new Receipt(id, state.status());
        if (source == null || !source.available()) throw sourceGone();
        if (!configured) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请先配置 DeepSeek 解析服务");
        if ("timeline".equals(state.pipeline())) {
            // Preserve paid success responses and lifetime counters. Explicit resume grants fresh attempts for failed calls.
            // DeepSeekCalls checkpoints syntactically valid JSON before ASR validates its text field.
            db.update("""
                    UPDATE parse_provider_call SET response_json=NULL WHERE task_id=? AND step_name LIKE 'asr-%'
                    AND response_json IS NOT NULL AND COALESCE(JSON_TYPE(JSON_EXTRACT(response_json,'$.text')),'') <> 'STRING'
                    """, id);
            db.update("UPDATE parse_provider_call SET attempt_base=attempts WHERE task_id=? AND response_json IS NULL", id);
        } else if (!canResumeOcr(id, version)) throw new ResponseStatusException(HttpStatus.CONFLICT, "该任务没有可恢复的 OCR 结果");
        db.update("UPDATE parse_task SET status='QUEUED',error_message=NULL,finished_at=NULL WHERE id=?", id);
        db.update("INSERT INTO parse_outbox(task_id) VALUES(?) ON DUPLICATE KEY UPDATE sent_at=NULL", id);
        return new Receipt(id, "QUEUED");
    }

    public Task task(long id) {
        return load(id, true);
    }

    Task taskMetadata(long id) {
        return load(id, false);
    }

    private Task load(long id, boolean includeSnapshot) {
        String snapshot = includeSnapshot ? "t.timeline" : "NULL AS timeline";
        return db.query("""
                SELECT t.id,t.status,t.error_message,%s,t.generation,t.attempts,t.chapter_count,t.pipeline,
                    TIMESTAMPDIFF(MICROSECOND,t.created_at,t.started_at) DIV 1000 AS queue_ms,
                    TIMESTAMPDIFF(MICROSECOND,t.created_at,t.finished_at) DIV 1000 AS elapsed_ms,
                    (%s) AS source_available,m.source_expires_at,t.results_expires_at,t.results_expires_at<=NOW(6) AS expired
                FROM parse_task t JOIN media_file m ON m.id=t.media_id WHERE t.id=?
                """.formatted(snapshot, MediaMapper.SOURCE_AVAILABLE), rs -> rs.next() ? readTask(rs) : null, id);
    }

    private Task readTask(ResultSet rs) throws SQLException {
        if (rs.getBoolean("expired")) throw resultsGone();
        return new Task(rs.getLong("id"), rs.getString("status"), rs.getString("error_message"), rs.getString("timeline"),
                rs.getLong("generation"), rs.getInt("attempts"), rs.getObject("queue_ms", Long.class),
                rs.getObject("elapsed_ms", Long.class), rs.getInt("chapter_count"),rs.getString("pipeline"),
                rs.getBoolean("source_available"), instant(rs,"source_expires_at"), instant(rs,"results_expires_at"));
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private Source lockTaskSource(long taskId) {
        Long media = db.query("SELECT media_id FROM parse_task WHERE id=?", rs -> rs.next() ? rs.getLong(1) : null, taskId);
        return media == null ? null : source(media, true);
    }

    private void startSourceRetention(long taskId) {
        db.update("""
                UPDATE media_file m JOIN parse_task t ON t.media_id=m.id SET m.source_expires_at=t.finished_at+INTERVAL 1 DAY
                WHERE t.id=? AND m.status='COMPLETED'
                """, taskId);
    }

    public Work work(long id) {
        return db.query("""
                SELECT t.identifier,t.parse_version,m.object_key,t.status,t.attempts,t.pipeline
                FROM parse_task t JOIN media_file m ON t.media_id=m.id WHERE t.id=?
                """, rs -> rs.next() ? new Work(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),rs.getString(6)) : null, id);
    }

    @Transactional
    public long begin(long id) {
        int changed = db.update("""
                UPDATE parse_task SET generation=generation+1,status='RUNNING',started_at=COALESCE(started_at,NOW(6))
                WHERE id=? AND status IN ('QUEUED','RUNNING')
                """, id);
        return changed == 0 ? 0 : db.queryForObject("SELECT generation FROM parse_task WHERE id=?", Long.class, id);
    }

    @Transactional
    public int reserveAttempt(long id, long generation) {
        int changed = db.update("""
                UPDATE parse_task SET attempts=attempts+1 WHERE id=? AND generation=? AND status='RUNNING' AND attempts<3
                """, id, generation);
        return changed == 0 ? 0 : db.queryForObject("SELECT attempts FROM parse_task WHERE id=?", Integer.class, id);
    }

    public Instant retryNotBefore(long id) {
        return db.query("SELECT retry_not_before FROM parse_task WHERE id=?", rs -> {
            Timestamp date = rs.next() ? rs.getTimestamp(1) : null;
            return date == null ? null : date.toInstant();
        }, id);
    }

    public String cachedCall(long id, String step) {
        return db.query("SELECT response_json FROM parse_provider_call WHERE task_id=? AND step_name=?",
                rs -> rs.next() ? rs.getString(1) : null, id, step);
    }

    @Transactional
    public int reserveCall(long id, long generation, String step) {
        // Acquire the same row used to fence the final task result. Incrementing both counters
        // in this transaction keeps the per-task audit count consistent with each stage budget.
        int active = db.update("UPDATE parse_task SET attempts=attempts+1 WHERE id=? AND generation=? AND status='RUNNING'",
                id, generation);
        if (active == 0) return 0;
        db.update("""
                INSERT INTO parse_provider_call(task_id,step_name) VALUES(?,?)
                ON DUPLICATE KEY UPDATE attempts=attempts
                """, id, step);
        int charged = db.update("""
                UPDATE parse_provider_call SET attempts=attempts+1
                WHERE task_id=? AND step_name=? AND attempts-attempt_base<3 AND response_json IS NULL
                """, id, step);
        if (charged == 0) {
            db.update("UPDATE parse_task SET attempts=attempts-1 WHERE id=?", id);
            return 0;
        }
        return db.queryForObject("SELECT attempts-attempt_base FROM parse_provider_call WHERE task_id=? AND step_name=?", Integer.class, id, step);
    }

    public boolean completeCall(long id, long generation, String step, String response) {
        return db.update("""
                UPDATE parse_provider_call c JOIN parse_task t ON t.id=c.task_id
                SET c.response_json=? WHERE t.id=? AND t.generation=? AND t.status='RUNNING'
                AND c.step_name=? AND c.response_json IS NULL
                """, response, id, generation, step) == 1;
    }

    public void deferAttempt(long id, long generation, Instant notBefore) {
        // A shorter delay from the other branch must not undo an outstanding Retry-After.
        Timestamp until = Timestamp.from(notBefore);
        db.update("""
                UPDATE parse_task SET retry_not_before=? WHERE id=? AND generation=? AND status='RUNNING'
                AND (retry_not_before IS NULL OR retry_not_before < ?)
                """, until, id, generation, until);
    }

    @Transactional
    public boolean succeed(long id, long generation, String timelineJson) {
        lockTaskSource(id);
        int changed = db.update("UPDATE parse_task SET status='SUCCEEDED',timeline=?,finished_at=NOW(6),results_expires_at=NOW(6)+INTERVAL 30 DAY WHERE id=? AND generation=? AND status='RUNNING'",
                timelineJson, id, generation);
        if (changed == 1) startSourceRetention(id);
        return changed == 1;
    }

    @Transactional
    public boolean succeedWithChapters(long id, long generation, String timelineJson, VideoContext context,
                                       List<VideoChapter> approved) {
        if (approved.isEmpty()) throw new IllegalArgumentException("缺少已审核章节");
        // This update locks the task row. A takeover or terminal result prevents all subsequent inserts.
        lockTaskSource(id);
        int changed = db.update("""
                UPDATE parse_task SET status='SUCCEEDED',timeline=JSON_REMOVE(?, '$.context', '$.segments'),
                    chapter_count=?,finished_at=NOW(6),results_expires_at=NOW(6)+INTERVAL 30 DAY
                    WHERE id=? AND generation=? AND status='RUNNING'
                """, timelineJson, approved.size(), id, generation);
        if (changed == 0) return false;
        startSourceRetention(id);
        double covered = 0;
        for (int i = 0; i < approved.size(); i++) {
            var chapter = approved.get(i);
            if (chapter.index() != i || chapter.startSeconds() != covered
                    || !Double.isFinite(chapter.endSeconds()) || chapter.endSeconds() <= covered)
                throw new IllegalArgumentException("章节时间窗不连续");
            covered = chapter.endSeconds();
        }
        var duration = db.queryForObject("SELECT timeline->>'$.durationSeconds' FROM parse_task WHERE id=?", Double.class, id);
        if (duration == null || Double.compare(duration, covered) != 0)
            throw new IllegalArgumentException("章节未覆盖完整视频时长");
        chapters.save(id, context, approved);
        return true;
    }

    @Transactional
    public boolean succeedWithTimeline(long id, long generation, String snapshot, VideoContext context,
                                       List<VideoChapter> outline, List<TimelineEntry> rows, String indexVersion) {
        if (!succeedWithChapters(id, generation, snapshot, context, outline)) return false;
        timeline.save(id, generation, rows);
        db.update("INSERT INTO parse_index_job(task_id,generation,index_version) VALUES(?,?,?)", id,generation,indexVersion);
        return true;
    }

    boolean exists(long id) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM parse_task WHERE id=? AND (results_expires_at IS NULL OR results_expires_at>NOW(6)))", Boolean.class, id));
    }

    String frameObjectKey(long id, int index) {
        if (index < 0) return null;
        return db.query("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(timeline,?)) FROM parse_task WHERE id=? AND status='SUCCEEDED'
                    AND (results_expires_at IS NULL OR results_expires_at>NOW(6))
                """, rs -> rs.next() ? rs.getString(1) : null, "$.frames[" + index + "].objectKey", id);
    }

    public boolean fail(long id, long generation, String reason) {
        return db.update("UPDATE parse_task SET status='FAILED',error_message=?,finished_at=NOW(6) WHERE id=? AND generation=? AND status='RUNNING'",
                reason.substring(0, Math.min(reason.length(), 512)), id, generation) == 1;
    }

    public List<Long> pendingDispatch(String version) {
        return db.queryForList("""
                SELECT o.task_id FROM parse_outbox o JOIN parse_task t ON o.task_id=t.id
                WHERE t.parse_version=? AND t.status IN ('QUEUED','RUNNING')
                  AND (o.sent_at IS NULL OR o.sent_at < NOW(6) - INTERVAL 15 MINUTE)
                ORDER BY o.sent_at,o.task_id LIMIT 32
                """, Long.class, version);
    }

    public void dispatched(long id) {
        db.update("UPDATE parse_outbox SET sent_at=NOW(6) WHERE task_id=?", id);
    }

    static class AdmissionLimited extends RuntimeException {
        final long waitMillis;
        AdmissionLimited(long waitMillis) { super("新解析任务过于频繁，请稍后重试"); this.waitMillis = waitMillis; }
    }
}
