ALTER TABLE parse_task
    ADD COLUMN chapter_count INT UNSIGNED NOT NULL DEFAULT 0;

CREATE TABLE parse_evidence (
    task_id BIGINT NOT NULL,
    evidence_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    entry_order INT UNSIGNED NOT NULL,
    source ENUM('FRAME','OCR','ASR') NOT NULL,
    start_seconds DOUBLE NOT NULL,
    end_seconds DOUBLE NOT NULL,
    frame_index INT UNSIGNED,
    evidence_text MEDIUMTEXT,
    PRIMARY KEY (task_id,evidence_id),
    UNIQUE KEY uk_evidence_order (task_id,entry_order),
    KEY idx_evidence_time (task_id,start_seconds),
    KEY idx_evidence_source_time (task_id,source,start_seconds),
    FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE parse_chapter (
    task_id BIGINT NOT NULL,
    chapter_index INT UNSIGNED NOT NULL,
    start_seconds DOUBLE NOT NULL,
    end_seconds DOUBLE NOT NULL,
    title VARCHAR(512) NOT NULL,
    summary MEDIUMTEXT NOT NULL,
    PRIMARY KEY (task_id,chapter_index),
    FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE parse_chapter_section (
    task_id BIGINT NOT NULL,
    chapter_index INT UNSIGNED NOT NULL,
    section_index INT UNSIGNED NOT NULL,
    evidence_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    section_text TEXT NOT NULL,
    PRIMARY KEY (task_id,chapter_index,section_index),
    FOREIGN KEY (task_id,chapter_index) REFERENCES parse_chapter(task_id,chapter_index) ON DELETE CASCADE,
    FOREIGN KEY (task_id,evidence_id) REFERENCES parse_evidence(task_id,evidence_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
