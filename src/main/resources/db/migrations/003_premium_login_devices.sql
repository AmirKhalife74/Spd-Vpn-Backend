ALTER TABLE accounts ADD COLUMN max_active_devices INTEGER
 CHECK (max_active_devices IS NULL OR
        (typeof(max_active_devices) = 'integer' AND max_active_devices BETWEEN 1 AND 2147483647));
ALTER TABLE user_sessions ADD COLUMN installation_hash TEXT;
ALTER TABLE user_sessions ADD COLUMN last_activity_at INTEGER;
ALTER TABLE user_sessions ADD COLUMN revoked_at INTEGER;
CREATE UNIQUE INDEX user_sessions_installation ON user_sessions(account_id, installation_hash);
