package com.videotrace.parse;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class IndexJobs {
    record Job(long task, long generation, long attempt) {}
    private final JdbcTemplate db;
    private final String version;

    IndexJobs(JdbcTemplate db, IndexSettings settings) {
        this.db = db;
        this.version = settings.version();
    }

    IndexService.State status(long task, long generation) {
        return db.query("""
                SELECT status,error FROM parse_index_job WHERE task_id=? AND generation=? AND index_version=?
                """, rs -> rs.next() ? new IndexService.State(rs.getString(1), rs.getString(2)) :
                new IndexService.State("MISSING", null), task, generation, version);
    }

    @Transactional
    public boolean requeue(long task, long generation) {
        db.update("""
                INSERT IGNORE INTO parse_index_job(task_id,generation,index_version)
                SELECT id,generation,? FROM parse_task WHERE id=? AND generation=? AND status='SUCCEEDED' AND pipeline='timeline'
                AND (results_expires_at IS NULL OR results_expires_at>NOW(6))
                """, version, task, generation);
        return db.update("""
                UPDATE parse_index_job j JOIN parse_task t ON t.id=j.task_id AND t.generation=j.generation
                SET j.status='PENDING',j.lease_until=NULL,j.error=NULL,j.next_attempt_at=NOW(6)
                WHERE j.task_id=? AND j.generation=? AND j.index_version=? AND j.status IN ('READY','FAILED')
                  AND t.status='SUCCEEDED' AND (t.results_expires_at IS NULL OR t.results_expires_at>NOW(6))
                """, task, generation, version) == 1;
    }

    void discover() {
        db.update("""
                INSERT IGNORE INTO parse_index_job(task_id,generation,index_version)
                SELECT t.id,t.generation,? FROM parse_task t WHERE t.status='SUCCEEDED' AND t.pipeline='timeline'
                AND (t.results_expires_at IS NULL OR t.results_expires_at>NOW(6))
                AND NOT EXISTS (SELECT 1 FROM parse_index_job j WHERE j.task_id=t.id AND j.generation=t.generation AND j.index_version=?)
                ORDER BY t.id LIMIT 16
                """, version, version);
    }

    @Transactional
    public Job claim() {
        List<Job> jobs = db.query("""
                SELECT j.task_id,j.generation,j.attempt FROM parse_index_job j
                JOIN parse_task t ON t.id=j.task_id AND t.generation=j.generation AND t.status='SUCCEEDED'
                WHERE (t.results_expires_at IS NULL OR t.results_expires_at>NOW(6))
                AND j.index_version=? AND ((j.status='PENDING' AND j.next_attempt_at<=NOW(6))
                        OR (j.status='BUILDING' AND j.lease_until<=NOW(6)))
                ORDER BY j.next_attempt_at,j.task_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs,n) -> new Job(rs.getLong(1),rs.getLong(2),rs.getLong(3) + 1), version);
        if (jobs.isEmpty()) return null;
        var job = jobs.getFirst();
        db.update("""
                UPDATE parse_index_job SET status='BUILDING', attempt=?,lease_until=NOW(6)+INTERVAL 120 SECOND,error=NULL
                WHERE task_id=? AND generation=? AND index_version=?
                """, job.attempt, job.task, job.generation, version);
        return job;
    }

    void renew(Job job) {
        int updated = db.update("""
                UPDATE parse_index_job j JOIN parse_task t ON t.id=j.task_id AND t.generation=j.generation AND t.status='SUCCEEDED'
                SET j.lease_until=NOW(6)+INTERVAL 120 SECOND
                WHERE (t.results_expires_at IS NULL OR t.results_expires_at>NOW(6))
                AND j.task_id=? AND j.generation=? AND j.index_version=? AND j.attempt=? AND j.status='BUILDING' AND j.lease_until>NOW(6)
                """, job.task, job.generation, version, job.attempt);
        if (updated != 1) throw new IllegalStateException("索引任务已被接管");
    }

    @FunctionalInterface
    interface BatchWriter { void write() throws Exception; }

    @Transactional(rollbackFor = Exception.class)
    public void writeCurrent(Job job, BatchWriter writer) throws Exception {
        // Keep the task lock through the bounded Qdrant write, so retirement cannot overtake the last upsert.
        boolean live = db.query("""
                SELECT 1 FROM parse_task WHERE id=? AND generation=? AND status='SUCCEEDED'
                  AND (results_expires_at IS NULL OR results_expires_at>NOW(6)) FOR UPDATE
                """, rs -> { return rs.next(); }, job.task(), job.generation());
        if (!live) throw new IllegalStateException("索引任务已失效");
        renew(job);
        writer.write();
    }

    boolean finish(Job job, String error) {
        return db.update("""
                UPDATE parse_index_job j JOIN parse_task t ON t.id=j.task_id AND t.generation=j.generation AND t.status='SUCCEEDED'
                SET j.status=?,j.error=?,j.lease_until=NULL
                WHERE (t.results_expires_at IS NULL OR t.results_expires_at>NOW(6))
                AND j.task_id=? AND j.generation=? AND j.index_version=? AND j.attempt=? AND j.status='BUILDING' AND j.lease_until>NOW(6)
                """, error == null ? "READY" : "FAILED", error, job.task, job.generation, version, job.attempt) == 1;
    }
}
