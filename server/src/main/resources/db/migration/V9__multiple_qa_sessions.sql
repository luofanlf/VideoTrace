-- Existing conversations remain the destination for clients that omit the session ID.
-- MySQL permits multiple NULL values in a unique index for explicitly created sessions.
ALTER TABLE qa_conversation
    ADD COLUMN default_session TINYINT UNSIGNED NULL DEFAULT 1,
    ADD UNIQUE KEY uk_conversation_default (task_id, generation, default_session),
    ADD KEY idx_conversation_activity (task_id, generation, updated_at, id),
    DROP INDEX uk_conversation_task;
