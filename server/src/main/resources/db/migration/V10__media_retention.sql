ALTER TABLE media_file
    ADD COLUMN source_expires_at DATETIME(6) NULL,
    ADD INDEX idx_source_expiry (status, source_expires_at, id);

ALTER TABLE parse_task
    ADD COLUMN results_expires_at DATETIME(6) NULL,
    ADD INDEX idx_result_expiry (results_expires_at, id);

-- Use the original publication date for retained results, including pre-migration tasks.
UPDATE parse_task SET results_expires_at = COALESCE(finished_at, started_at, created_at) + INTERVAL 30 DAY
WHERE status = 'SUCCEEDED';

UPDATE media_file m JOIN (
    SELECT media_id, MAX(COALESCE(finished_at, started_at, created_at)) AS published_at
    FROM parse_task WHERE status = 'SUCCEEDED' GROUP BY media_id
) t ON t.media_id = m.id SET m.source_expires_at = t.published_at + INTERVAL 1 DAY;

-- External objects can outlive the SQL transaction. Keep their cleanup job until deletion succeeds.
CREATE TABLE parse_result_cleanup (
    task_id BIGINT NOT NULL PRIMARY KEY,
    remove_vectors BOOLEAN NOT NULL,
    retry_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_result_cleanup_due (retry_at,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
