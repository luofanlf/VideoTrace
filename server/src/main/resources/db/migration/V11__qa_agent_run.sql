-- One row per attempted agent run. The answer message is linked after the conversation transaction
-- commits; trace_json keeps the bounded step list for page replay and evaluation.
CREATE TABLE qa_agent_run (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    conversation_id BIGINT NOT NULL,
    message_id BIGINT NULL,
    task_id BIGINT NOT NULL,
    generation BIGINT NOT NULL,
    question MEDIUMTEXT NOT NULL,
    status ENUM('RUNNING','SUCCEEDED','FALLBACK','FAILED') NOT NULL,
    iterations INT NOT NULL DEFAULT 0,
    tool_calls INT NOT NULL DEFAULT 0,
    prompt_tokens INT NULL,
    completion_tokens INT NULL,
    elapsed_ms INT NULL,
    trace_json JSON NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_agent_run_message (message_id),
    KEY idx_agent_run_conversation (conversation_id, created_at),
    FOREIGN KEY (conversation_id) REFERENCES qa_conversation(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
