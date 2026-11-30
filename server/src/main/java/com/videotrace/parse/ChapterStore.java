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
                rs.getString(5), List.of(), keywords(rs.getString(6))), taskId);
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
        for (var chapter : chapters) {
            var sections = chapter.sections();
            db.batchUpdate("""
                    INSERT INTO parse_chapter_section(task_id,chapter_index,section_index,evidence_id,section_text)
                    VALUES(?,?,?,?,?)
                    """, IntStream.range(0, sections.size()).boxed().toList(), 100, (s, index) -> {
                var section = sections.get(index);
                s.setLong(1, taskId);
                s.setInt(2, chapter.index());
                s.setInt(3, index);
                s.setString(4, section.evidenceId());
                s.setString(5, section.text());
            });
        }
    }

    List<Heading> headings(long taskId) {
        return db.query("""
                SELECT chapter_index,start_seconds,end_seconds,title FROM parse_chapter
                WHERE task_id=? ORDER BY chapter_index
                """, (rs, n) -> new Heading(rs.getInt(1), rs.getDouble(2), rs.getDouble(3), rs.getString(4)), taskId);
    }

    VideoChapter chapter(long taskId, int index) {
        // Read citation times from the referenced observation, including ASR spanning adjacent windows.
        return db.query("""
                SELECT c.start_seconds,c.end_seconds,c.title,c.summary,
                       e.start_seconds,e.end_seconds,s.section_text,s.evidence_id,c.keywords
                FROM parse_chapter c
                LEFT JOIN parse_chapter_section s ON s.task_id=c.task_id AND s.chapter_index=c.chapter_index
                LEFT JOIN parse_evidence e ON e.task_id=s.task_id AND e.evidence_id=s.evidence_id
                WHERE c.task_id=? AND c.chapter_index=? ORDER BY s.section_index
                """, rs -> {
            if (!rs.next()) return null;
            double start = rs.getDouble(1), end = rs.getDouble(2);
            String title = rs.getString(3), summary = rs.getString(4);
            var keywords = keywords(rs.getString(9));
            var sections = new ArrayList<VideoReport.Section>();
            do {
                String citation = rs.getString(8);
                if (citation != null) sections.add(new VideoReport.Section(rs.getDouble(5), rs.getDouble(6), rs.getString(7), citation));
            } while (rs.next());
            return new VideoChapter(index, start, end, title, summary, List.copyOf(sections), keywords);
        }, taskId, index);
    }

    VideoContext context(long taskId) {
        return new VideoContext(db.query("""
                SELECT evidence_id,source,start_seconds,end_seconds,frame_index,evidence_text FROM parse_evidence
                WHERE task_id=? ORDER BY entry_order
                """, (rs, n) -> new VideoContext.Evidence(rs.getString(1), VideoContext.Source.valueOf(rs.getString(2)),
                rs.getDouble(3), rs.getDouble(4), rs.getObject(5, Integer.class), rs.getString(6)), taskId));
    }
}
