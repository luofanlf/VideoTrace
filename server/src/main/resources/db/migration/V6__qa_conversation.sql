CREATE TABLE qa_conversation (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    generation BIGINT NOT NULL,
    summary MEDIUMTEXT NULL,
    summary_through_turn INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_conversation_task (task_id, generation),
    FOREIGN KEY (task_id) REFERENCES parse_task(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE qa_message (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    conversation_id BIGINT NOT NULL,
    turn_no INT NOT NULL,
    role ENUM('USER','ASSISTANT') NOT NULL,
    content MEDIUMTEXT NOT NULL,
    citations JSON NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_message_turn (conversation_id, turn_no, role),
    FOREIGN KEY (conversation_id) REFERENCES qa_conversation(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
