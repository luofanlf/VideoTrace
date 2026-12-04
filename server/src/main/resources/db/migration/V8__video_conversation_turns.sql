-- Number video turns independently so intervening social messages do not displace video memory.
ALTER TABLE qa_message ADD COLUMN video_turn_no INT NULL;
UPDATE qa_message SET video_turn_no = turn_no;
ALTER TABLE qa_message ADD UNIQUE KEY uk_message_video_turn (conversation_id, video_turn_no, role);
