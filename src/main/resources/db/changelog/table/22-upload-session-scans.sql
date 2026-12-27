--liquibase formatted sql
--changeset codex:22-upload-session-scans
CREATE INDEX upload_sessions_maintenance_scan ON upload_sessions(created_at, id) WHERE cleaned = false;
CREATE INDEX upload_sessions_finalizing_scan ON upload_sessions(created_at, id) WHERE state = 'FINALIZING';
CREATE INDEX upload_sessions_result_scan ON upload_sessions(finished_at, id)
    WHERE cleaned = true AND state IN ('COMPLETED', 'CANCELLED', 'FAILED', 'EXPIRED');
