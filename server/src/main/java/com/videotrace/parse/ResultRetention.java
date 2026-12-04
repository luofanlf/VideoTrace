package com.videotrace.parse;

import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectsArgs;
import io.minio.messages.DeleteObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class ResultRetention {
    private record Cleanup(long taskId, boolean removeVectors) {}
    private static final Logger log = LoggerFactory.getLogger(ResultRetention.class);
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final MinioClient storage;
    private final String bucket;
    private final QdrantIndex vectors;
    private final Bm25IndexCache lexical;

    ResultRetention(JdbcTemplate db, PlatformTransactionManager manager, MinioClient storage,
                    @Value("${videotrace.bucket}") String bucket, QdrantIndex vectors, Bm25IndexCache lexical) {
        this.db = db;
        this.transactions = new TransactionTemplate(manager);
        this.storage = storage;
        this.bucket = bucket;
        this.vectors = vectors;
        this.lexical = lexical;
    }

    // Caller owns a transaction. Keep only the expired task ID to finish external cleanup after a crash.
    static boolean retireExpired(JdbcTemplate db, long taskId) {
        String pipeline = db.query("""
                SELECT pipeline FROM parse_task WHERE id=? AND status='SUCCEEDED'
                  AND results_expires_at<=NOW(6) FOR UPDATE
                """, rs -> rs.next() ? rs.getString(1) : null, taskId);
        if (pipeline == null) return false;
        db.update("INSERT INTO parse_result_cleanup(task_id,remove_vectors) VALUES(?,?)", taskId, "timeline".equals(pipeline));
        db.update("DELETE FROM parse_outbox WHERE task_id=?", taskId);
        db.update("DELETE FROM parse_task WHERE id=?", taskId);
        return true;
    }

    @Scheduled(fixedDelayString = "${videotrace.retention.sweep-ms:60000}",
               initialDelayString = "${videotrace.retention.sweep-ms:60000}")
    void sweep() {
        var due = db.queryForList("""
                SELECT id FROM parse_task WHERE status='SUCCEEDED' AND results_expires_at<=NOW(6)
                ORDER BY results_expires_at,id LIMIT 64
                """, Long.class);
        for (long task : due) {
            transactions.executeWithoutResult(status -> retireExpired(db, task));
        }
        // The JVM that retires a task may differ from the JVM that warmed its in-memory Lucene index.
        evictExpiredCaches();
        var jobs = db.query("""
                SELECT task_id,remove_vectors FROM parse_result_cleanup WHERE retry_at<=NOW(6)
                ORDER BY retry_at,task_id LIMIT 64
                """, (rs, n) -> new Cleanup(rs.getLong(1), rs.getBoolean(2)));
        for (var job : jobs) {
            long id = job.taskId();
            if (db.update("""
                    UPDATE parse_result_cleanup SET retry_at=NOW(6)+INTERVAL 5 MINUTE
                    WHERE task_id=? AND retry_at<=NOW(6)
                    """, id) == 0) continue;
            try {
                removeFrames(id);
                if (job.removeVectors()) vectors.deleteTask(id);
                db.update("DELETE FROM parse_result_cleanup WHERE task_id=?", id);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception failure) {
                log.warn("任务 {} 的过期数据清理将重试", id, failure);
            }
        }
    }

    private void evictExpiredCaches() {
        var cached = lexical.cachedTasks();
        if (cached.isEmpty()) return;
        var slots = String.join(",", Collections.nCopies(cached.size(), "?"));
        var live = new HashSet<>(db.queryForList("SELECT id FROM parse_task WHERE id IN (" + slots
                + ") AND (results_expires_at IS NULL OR results_expires_at>NOW(6))", Long.class, cached.toArray()));
        for (long task : cached) {
            if (live.contains(task)) continue;
            try { lexical.evict(task); }
            catch (IOException e) { log.warn("任务 {} 本地关键词索引回收失败", task, e); }
        }
    }

    private void removeFrames(long taskId) throws Exception {
        String prefix = "parse-frames/" + taskId + "/";
        var pending = new ArrayList<DeleteObject>();
        var listing = storage.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(prefix)
                .recursive(true).includeVersions(true).build());
        for (var result : listing) {
            var object = result.get();
            if (!object.objectName().startsWith(prefix)) throw new IOException("帧对象超出任务目录");
            pending.add(new DeleteObject(object.objectName(), object.versionId()));
            if (pending.size() == 1000) deleteBatch(pending);
        }
        if (!pending.isEmpty()) deleteBatch(pending);
    }

    private void deleteBatch(ArrayList<DeleteObject> batch) throws Exception {
        var errors = storage.removeObjects(RemoveObjectsArgs.builder().bucket(bucket).objects(batch).build());
        for (var result : errors) throw new IOException("过期帧删除失败：" + result.get().code());
        batch.clear();
    }
}
