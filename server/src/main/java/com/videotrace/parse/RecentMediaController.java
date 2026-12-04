package com.videotrace.parse;

import com.videotrace.upload.MediaMapper;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RecentMediaController {
    record Media(long mediaId, String filename, long totalSize, Instant createdAt, String status,
                 boolean sourceAvailable, Instant sourceExpiresAt, Instant resultsExpireAt) {}
    private final JdbcTemplate db;
    private final DeepSeekSettings settings;

    RecentMediaController(JdbcTemplate db, DeepSeekSettings settings) {
        this.db = db;
        this.settings = settings;
    }

    @GetMapping("/api/media/recent")
    List<Media> recent() {
        return db.query("""
                SELECT m.id, m.filename, m.total_size, m.created_at, t.status,
                    (%s) AS source_available,m.source_expires_at,t.results_expires_at
                FROM media_file m
                LEFT JOIN parse_task t ON t.media_id=m.id AND t.parse_version=?
                    AND (t.results_expires_at IS NULL OR t.results_expires_at>NOW(6))
                WHERE (%s) OR (t.status='SUCCEEDED')
                ORDER BY m.created_at DESC, m.id DESC LIMIT 20
                """.formatted(MediaMapper.SOURCE_AVAILABLE, MediaMapper.SOURCE_AVAILABLE), (r, n) -> new Media(r.getLong(1),
                        r.getString(2), r.getLong(3),r.getTimestamp(4).toInstant(), r.getString(5),r.getBoolean(6),
                        TaskStore.instant(r,"source_expires_at"),TaskStore.instant(r,"results_expires_at")), settings.version());
    }
}
