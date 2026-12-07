CREATE TABLE administrators (
 id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE COLLATE NOCASE, password_hash TEXT NOT NULL,
 created_at INTEGER NOT NULL
);
CREATE TABLE plans (id TEXT PRIMARY KEY, document TEXT NOT NULL);
CREATE TABLE accounts (
 id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE COLLATE NOCASE, password_hash TEXT NOT NULL,
 plan_id TEXT NOT NULL REFERENCES plans(id), created_at INTEGER NOT NULL,
 expires_at INTEGER, quota_bytes INTEGER, disabled INTEGER NOT NULL DEFAULT 0,
 pg_id INTEGER UNIQUE, pg_username TEXT NOT NULL UNIQUE, marker TEXT NOT NULL UNIQUE,
 confirmed TEXT, observed_at INTEGER, sync_state TEXT NOT NULL DEFAULT 'PENDING', last_error TEXT
);
CREATE TABLE operations (
 id TEXT PRIMARY KEY, request_key TEXT NOT NULL UNIQUE, fingerprint TEXT NOT NULL,
 account_id TEXT NOT NULL REFERENCES accounts(id), kind TEXT NOT NULL,
 target TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING', attempts INTEGER NOT NULL DEFAULT 0,
 created_at INTEGER NOT NULL, error_code TEXT
);
CREATE INDEX operations_pending ON operations(state, created_at);
CREATE TABLE admin_sessions (
 token_hash TEXT PRIMARY KEY, admin_id TEXT NOT NULL REFERENCES administrators(id),
 csrf TEXT NOT NULL, expires_at INTEGER NOT NULL
);
CREATE TABLE user_sessions (
 id TEXT PRIMARY KEY, account_id TEXT NOT NULL REFERENCES accounts(id),
 access_hash TEXT NOT NULL UNIQUE, refresh_hash TEXT NOT NULL UNIQUE,
 access_expires_at INTEGER NOT NULL, refresh_expires_at INTEGER NOT NULL
);
CREATE INDEX user_sessions_account ON user_sessions(account_id);
CREATE TABLE login_attempts (scope TEXT NOT NULL, at INTEGER NOT NULL);
CREATE INDEX login_attempt_scope ON login_attempts(scope, at);
CREATE TABLE audit_events (
 id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT NOT NULL, action TEXT NOT NULL,
 account_id TEXT, operation_id TEXT, at INTEGER NOT NULL
);
CREATE TABLE installation (id TEXT PRIMARY KEY);
