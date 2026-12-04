package com.videotrace.parse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class TimelineStore {
    private static final String SELECT = "SELECT seq,start_seconds,end_seconds,text,src FROM parse_timeline WHERE task_id=? AND generation=? ";
    private final JdbcTemplate db;
    private final ObjectMapper json;
    TimelineStore(JdbcTemplate db, ObjectMapper json) { this.db = db; this.json = json; }

    void save(long task, long generation, List<TimelineEntry> rows) {
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).seq() != i || (i > 0 && rows.get(i).startSeconds() < rows.get(i-1).startSeconds()))
                throw new IllegalArgumentException("时间轴行序无效");
        }
        db.batchUpdate("INSERT INTO parse_timeline(task_id,generation,seq,start_seconds,end_seconds,text,src) VALUES(?,?,?,?,?,?,?)",
                rows, 200, (s,r) -> {
                    s.setLong(1, task); s.setLong(2, generation); s.setInt(3, r.seq());
                    s.setDouble(4, r.startSeconds()); s.setDouble(5, r.endSeconds()); s.setString(6, r.text());
                    try { s.setString(7, json.writeValueAsString(r.src())); }
                    catch (JsonProcessingException e) { throw new SQLException("时间轴来源格式无效", e); }
                });
    }

    List<TimelineEntry> all(long task, long generation) {
        return db.query(SELECT + "ORDER BY seq", this::read, task, generation);
    }

    List<TimelineEntry> at(long task, long generation, double seconds) {
        return db.query(SELECT + "AND start_seconds <= ? AND end_seconds > ? ORDER BY seq",
                this::read, task, generation, seconds, seconds);
    }

    List<TimelineEntry> between(long task, long generation, double start, double end) {
        return db.query(SELECT + "AND start_seconds < ? AND end_seconds > ? ORDER BY seq",
                this::read, task, generation, end, start);
    }

    TimelineEntry representative(long task, long generation, double start, double end) {
        // Fetch one real source near the middle of an uncovered chapter, preferring text to a frame alone.
        var rows = db.query(SELECT + """
                AND start_seconds < ? AND end_seconds > ?
                AND (TRIM(text) <> '' OR JSON_CONTAINS(src, JSON_OBJECT('type','FRAME')))
                ORDER BY (TRIM(text) = ''), ABS((start_seconds + end_seconds) / 2 - ?), seq
                LIMIT 1
                """, this::read, task, generation, end, start, start + (end - start) / 2);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    List<TimelineEntry> sample(long task, long generation, int slots) {
        // Take one source per chronological bucket. Prefer text when present, but retain frame-only footage.
        // The final bucket uses its latest source so a short visual overview can include the closing scene.
        var ids = db.queryForList("""
                SELECT CASE WHEN bucket = ? THEN COALESCE(MAX(text_seq), MAX(seq))
                            ELSE COALESCE(MIN(text_seq), MIN(seq)) END
                FROM (
                    SELECT seq, CASE WHEN TRIM(text) <> '' THEN seq END AS text_seq,
                           NTILE(?) OVER (ORDER BY seq) AS bucket
                    FROM parse_timeline WHERE task_id=? AND generation=?
                      AND (TRIM(text) <> '' OR JSON_CONTAINS(src, JSON_OBJECT('type','FRAME')))
                ) AS sources GROUP BY bucket
                """, Integer.class, slots, slots, task, generation);
        return bySeq(task, generation, ids);
    }

    List<TimelineEntry> bySeq(long task, long generation, java.util.Collection<Integer> seqs) {
        if (seqs.isEmpty()) return List.of();
        var args = new java.util.ArrayList<Object>(seqs.size() + 2);
        args.add(task); args.add(generation); args.addAll(seqs);
        String slots = String.join(",", java.util.Collections.nCopies(seqs.size(), "?"));
        return db.query(SELECT + "AND seq IN (" + slots + ") ORDER BY seq", this::read, args.toArray());
    }

    List<TimelineEntry> evidenceBySeq(long taskId, long generation, List<Integer> seqs) {
        var distinct = seqs.stream().filter(seq -> seq != null && seq >= 0).distinct().limit(3).toList();
        return bySeq(taskId, generation, distinct);
    }

    private TimelineEntry read(ResultSet rs, int n) throws SQLException {
        try {
            return new TimelineEntry(rs.getInt(1), rs.getDouble(2), rs.getDouble(3), rs.getString(4),
                    json.readValue(rs.getString(5), new TypeReference<List<TimelineSource>>() {}));
        } catch (JsonProcessingException e) { throw new SQLException("时间轴来源格式无效", e); }
    }
}
