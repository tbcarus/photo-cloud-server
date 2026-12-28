--liquibase formatted sql
--changeset codex:23-upload-finalization-retries
ALTER TABLE upload_sessions ADD COLUMN finalization_attempts integer NOT NULL DEFAULT 0;
ALTER TABLE upload_sessions ADD COLUMN finalization_retry_at timestamptz;
