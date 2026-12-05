CREATE TABLE extension_collect_tickets (
    ticket_hash CHAR(64) NOT NULL PRIMARY KEY,
    task_id VARCHAR(128) NOT NULL,
    action VARCHAR(32) NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    KEY idx_extension_collect_tickets_expires (expires_at_ms)
);
