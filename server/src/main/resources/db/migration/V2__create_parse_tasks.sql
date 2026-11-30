CREATE TABLE parse_task (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    media_id BIGINT NOT NULL,
    identifier CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    parse_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'QUEUED',
    generation BIGINT NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    retry_not_before DATETIME(3),
    timeline JSON,
    error_message VARCHAR(512),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    started_at DATETIME(6),
    finished_at DATETIME(6),
    UNIQUE KEY uk_parse_content_version (identifier, parse_version),
    KEY idx_parse_media_version (media_id, parse_version),
    FOREIGN KEY (media_id) REFERENCES media_file (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE parse_outbox (
    task_id BIGINT NOT NULL PRIMARY KEY,
    sent_at DATETIME(6),
    KEY idx_dispatch (sent_at),
    FOREIGN KEY (task_id) REFERENCES parse_task (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
