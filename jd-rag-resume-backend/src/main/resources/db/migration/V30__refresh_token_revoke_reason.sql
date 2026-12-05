ALTER TABLE refresh_token ADD COLUMN revoke_reason VARCHAR(64) NULL;

UPDATE refresh_token
SET revoke_reason = replaced_by_hash,
    replaced_by_hash = NULL
WHERE replaced_by_hash IS NOT NULL
  AND (CHAR_LENGTH(replaced_by_hash) <> 64 OR NOT (replaced_by_hash REGEXP '^[0-9a-fA-F]{64}$'));
