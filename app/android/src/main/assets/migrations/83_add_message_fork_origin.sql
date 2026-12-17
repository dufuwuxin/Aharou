ALTER TABLE chat_sessions ADD COLUMN forkParentSessionId TEXT;
ALTER TABLE chat_sessions ADD COLUMN forkAnchorMessageId TEXT;
CREATE INDEX index_chat_sessions_forkParentSessionId_updatedAt ON chat_sessions(forkParentSessionId, updatedAt);
