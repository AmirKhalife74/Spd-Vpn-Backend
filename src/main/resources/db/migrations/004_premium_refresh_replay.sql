CREATE TABLE refresh_replays (
 session_id TEXT PRIMARY KEY REFERENCES user_sessions(id) ON DELETE CASCADE,
 previous_refresh_hash TEXT NOT NULL UNIQUE,
 operation_hash TEXT NOT NULL,
 nonce TEXT NOT NULL,
 expires_at INTEGER NOT NULL
);
CREATE INDEX refresh_replays_expiry ON refresh_replays(expires_at);
