package com.videotrace.parse;

import java.sql.Types;
import java.sql.SQLException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class ChapterStore {
    record Heading(int index, double startSeconds, double endSeconds, String title) {}

    private final JdbcTemplate db;

    private final ObjectMapper json;

    ChapterStore(JdbcTemplate db, ObjectMapper json) { this.db = db; this.json = json; }

    private List<String> keywords(String value) throws SQLException {
        if (value == null) return List.of();
        try { return json.readValue(value, new TypeReference<List<String>>() {}); }
        catch (JsonProcessingException e) { throw new SQLException("大纲关键词格式无效", e); }
    }

    List<VideoChapter> outline(long taskId) {
        return db.query("""
                SELECT chapter_index,start_seconds,end_seconds,title,summary,keywords FROM parse_chapter
                WHERE task_id=? ORDER BY chapter_index
                """, (rs, n) -> new VideoChapter(rs.getInt(1), rs.getDouble(2), rs.getDouble(3), rs.getString(4),
                rs.getString(5), keywords(rs.getString(6))), taskId);
    }

    // Called only inside the fenced final publication transaction.
    void save(long taskId, VideoContext context, List<VideoChapter> chapters) {
        var items = context.evidence();
        db.batchUpdate("""
                INSERT INTO parse_evidence(task_id,evidence_id,entry_order,source,start_seconds,end_seconds,frame_index,evidence_text)
                VALUES(?,?,?,?,?,?,?,?)
                """, IntStream.range(0, items.size()).boxed().toList(), 250, (s, index) -> {
            var item = items.get(index);
            s.setLong(1, taskId);
            s.setString(2, item.id());
            s.setInt(3, index);
            s.setString(4, item.source().name());
            s.setDouble(5, item.startSeconds());
            s.setDouble(6, item.endSeconds());
            s.setObject(7, item.frameIndex(), Types.INTEGER);
            s.setString(8, item.text());
        });
        db.batchUpdate("""
                INSERT INTO parse_chapter(task_id,chapter_index,start_seconds,end_seconds,title,summary,keywords) VALUES(?,?,?,?,?,?,?)
                """, chapters, 100, (s, chapter) -> {
            s.setLong(1, taskId);
            s.setInt(2, chapter.index());
            s.setDouble(3, chapter.startSeconds());
            s.setDouble(4, chapter.endSeconds());
            s.setString(5, chapter.title());
            s.setString(6, chapter.summary());
            try { s.setString(7, chapter.keywords().isEmpty() ? null : json.writeValueAsString(chapter.keywords())); }
            catch (JsonProcessingException e) { throw new SQLException("大纲关键词格式无效", e); }
        });
    }

    List<Heading> headings(long taskId) {
        return db.query("""
                SELECT chapter_index,start_seconds,end_seconds,title FROM parse_chapter
                WHERE task_id=? ORDER BY chapter_index
                """, (rs, n) -> new Heading(rs.getInt(1), rs.getDouble(2), rs.getDouble(3), rs.getString(4)), taskId);
    }

    VideoChapter chapter(long taskId, int index) {
        return db.query("""
                SELECT start_seconds,end_seconds,title,summary,keywords FROM parse_chapter
                WHERE task_id=? AND chapter_index=?
                """, rs -> rs.next() ? new VideoChapter(index, rs.getDouble(1), rs.getDouble(2), rs.getString(3),
                rs.getString(4), keywords(rs.getString(5))) : null, taskId, index);
    }

    VideoContext context(long taskId) {
        var items = new ArrayList<VideoContext.Evidence>();
        db.query("""
                SELECT evidence_id,source,start_seconds,end_seconds,frame_index,evidence_text FROM parse_evidence
                WHERE task_id=? ORDER BY entry_order
                """, rs -> {
            try {
                items.add(new VideoContext.Evidence(rs.getString(1), VideoContext.Source.valueOf(rs.getString(2)),
                        rs.getDouble(3), rs.getDouble(4), rs.getObject(5, Integer.class), rs.getString(6)));
            } catch (IllegalArgumentException removedSource) {
                // Historical rows may still contain the removed OCR source; ignore them for reading.
            }
        }, taskId);
        return new VideoContext(items);
    }
}
