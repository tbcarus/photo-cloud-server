--liquibase formatted sql
--changeset codex:21-upload-session-captured-at
ALTER TABLE upload_sessions ADD COLUMN captured_at TIMESTAMP WITH TIME ZONE;
