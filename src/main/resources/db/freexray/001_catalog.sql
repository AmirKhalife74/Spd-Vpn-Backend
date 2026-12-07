CREATE TABLE sources (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    url_secret TEXT NOT NULL,
    permission_evidence TEXT NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('PENDING','APPROVED','PAUSED','WITHDRAWN')),
    approval_epoch INTEGER NOT NULL DEFAULT 0,
    ttl_ms INTEGER NOT NULL,
    last_fetch_at INTEGER,
    last_success_at INTEGER,
    rejected_count INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE source_audit (
    sequence INTEGER PRIMARY KEY,
    source_id TEXT NOT NULL REFERENCES sources(id),
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    occurred_at INTEGER NOT NULL
);
CREATE TABLE endpoints (
    id TEXT PRIMARY KEY,
    fingerprint TEXT NOT NULL UNIQUE
);
CREATE TABLE source_profiles (
    source_id TEXT NOT NULL REFERENCES sources(id),
    endpoint_id TEXT NOT NULL REFERENCES endpoints(id),
    revision INTEGER NOT NULL,
    content_fingerprint TEXT NOT NULL,
    profile_secret TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    present INTEGER NOT NULL CHECK(present IN (0,1)),
    PRIMARY KEY(source_id, endpoint_id)
);
CREATE INDEX source_profiles_expiry ON source_profiles(expires_at);
