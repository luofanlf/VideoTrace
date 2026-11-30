CREATE TABLE parse_provider_call (
    task_id BIGINT NOT NULL,
    step_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    response_json JSON,
    PRIMARY KEY (task_id, step_name),
    FOREIGN KEY (task_id) REFERENCES parse_task (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
