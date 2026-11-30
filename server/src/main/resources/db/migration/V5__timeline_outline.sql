ALTER TABLE parse_task ADD COLUMN pipeline VARCHAR(16) NOT NULL DEFAULT 'legacy';
ALTER TABLE parse_chapter ADD COLUMN keywords JSON NULL;
ALTER TABLE parse_provider_call ADD COLUMN attempt_base INT NOT NULL DEFAULT 0;

CREATE TABLE parse_timeline (
    task_id BIGINT NOT NULL, generation BIGINT NOT NULL, seq INT UNSIGNED NOT NULL,
    start_seconds DOUBLE NOT NULL, end_seconds DOUBLE NOT NULL,
    text MEDIUMTEXT NOT NULL, src JSON NOT NULL,
    PRIMARY KEY (task_id,generation,seq),
    KEY idx_timeline_time (task_id,generation,start_seconds),
    CHECK (end_seconds > start_seconds),
    CHECK (JSON_LENGTH(src) > 0),
    FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE parse_index_job (
    task_id BIGINT NOT NULL, generation BIGINT NOT NULL,
    index_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING',
    attempt BIGINT NOT NULL DEFAULT 0, lease_until DATETIME(6) NULL,
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    error VARCHAR(512) NULL,
    PRIMARY KEY (task_id,generation,index_version),
    KEY idx_index_claim (index_version,status,next_attempt_at),
    FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
