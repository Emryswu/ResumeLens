ALTER TABLE rate_limit_buckets
    ADD COLUMN owner_hash CHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN is_subject TINYINT(1) NOT NULL DEFAULT 0,
    ADD KEY idx_rate_limit_bucket_owner (owner_hash, is_subject, updated_at_ms);
