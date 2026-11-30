package com.videotrace.upload;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MediaMapper {
    record CompletedMedia(long id, long totalSize) {}

    @Select("SELECT id, total_size AS totalSize FROM media_file WHERE identifier = #{identifier} AND status = 'COMPLETED'")
    CompletedMedia findCompleted(String identifier);

    @Insert("""
        INSERT INTO media_file(identifier, filename, total_size, object_key, status)
        VALUES (#{identifier}, #{filename}, #{size}, #{objectKey}, 'COMPLETED')
        ON DUPLICATE KEY UPDATE id = id
        """)
    void recordCompletion(@Param("identifier") String identifier, @Param("filename") String filename,
                          @Param("size") long size, @Param("objectKey") String objectKey);
}
