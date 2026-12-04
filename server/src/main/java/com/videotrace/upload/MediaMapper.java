package com.videotrace.upload;

import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface MediaMapper {
    String ACTIVE_PARSE = """
            EXISTS (SELECT 1 FROM parse_task active WHERE active.media_id=m.id AND active.status IN ('QUEUED','RUNNING'))
            """;
    String SOURCE_AVAILABLE = "m.status='COMPLETED' AND (m.source_expires_at IS NULL OR m.source_expires_at>NOW(6) OR "
            + ACTIVE_PARSE + ")";
    record CompletedMedia(long id, long totalSize) {}
    record StoredSource(long id, long totalSize, String objectKey, String status, boolean available) {}
    record DueSource(long id, String identifier) {}

    @Select("SELECT m.id, m.total_size AS totalSize FROM media_file m WHERE m.identifier=#{identifier} AND " + SOURCE_AVAILABLE)
    CompletedMedia findCompleted(String identifier);

    @Select("SELECT m.id, m.total_size AS totalSize, m.object_key AS objectKey, m.status, ("
            + SOURCE_AVAILABLE + ") AS available FROM media_file m WHERE m.identifier=#{identifier} FOR UPDATE")
    StoredSource lockSource(String identifier);

    @Select("SELECT m.id,m.identifier FROM media_file m WHERE m.id>#{cursor} AND m.status='COMPLETED' "
            + "AND m.source_expires_at<=NOW(6) AND NOT " + ACTIVE_PARSE + " ORDER BY m.id LIMIT 100")
    List<DueSource> sourcesDue(long cursor);

    @Update("UPDATE media_file SET status='EXPIRED' WHERE id=#{id}")
    void markExpired(long id);

    @Insert("""
        INSERT INTO media_file(identifier, filename, total_size, object_key, status)
        VALUES (#{identifier}, #{filename}, #{size}, #{objectKey}, 'COMPLETED')
        ON DUPLICATE KEY UPDATE object_key=#{objectKey}, status='COMPLETED',
            source_expires_at=IF(source_expires_at IS NULL,NULL,NOW(6) + INTERVAL 1 DAY)
        """)
    void recordCompletion(@Param("identifier") String identifier, @Param("filename") String filename,
                          @Param("size") long size, @Param("objectKey") String objectKey);
}
