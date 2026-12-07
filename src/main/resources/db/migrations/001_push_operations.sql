-- Additive Phase 2 schema. Existing JSON content is not rewritten.
CREATE TABLE registrations(id TEXT PRIMARY KEY, installation_hash TEXT NOT NULL, platform TEXT NOT NULL, credential_hash TEXT NOT NULL, token_cipher TEXT, token_hash TEXT UNIQUE, version TEXT NOT NULL, version_code INTEGER NOT NULL, tier TEXT NOT NULL, subject_hash TEXT, entitlement_until INTEGER NOT NULL, enabled INTEGER NOT NULL, marketing INTEGER NOT NULL, test_alias TEXT UNIQUE, updated INTEGER NOT NULL, UNIQUE(installation_hash,platform));
CREATE TABLE notifications(id TEXT PRIMARY KEY, draft TEXT NOT NULL, created INTEGER NOT NULL, updated INTEGER NOT NULL, locked INTEGER NOT NULL DEFAULT 0);
CREATE TABLE jobs(id TEXT PRIMARY KEY, notification_id TEXT NOT NULL REFERENCES notifications(id), operation_key TEXT UNIQUE NOT NULL, request_hash TEXT NOT NULL, payload TEXT NOT NULL, test INTEGER NOT NULL, created INTEGER NOT NULL, published INTEGER NOT NULL DEFAULT 0);
CREATE TABLE targets(job_id TEXT NOT NULL REFERENCES jobs(id) ON DELETE CASCADE, registration_id TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING', attempts INTEGER NOT NULL DEFAULT 0, budget INTEGER NOT NULL DEFAULT 5, retried INTEGER NOT NULL DEFAULT 0, due INTEGER NOT NULL, lease INTEGER NOT NULL DEFAULT 0, error TEXT, updated INTEGER NOT NULL, PRIMARY KEY(job_id,registration_id));
CREATE INDEX target_due ON targets(state,due,lease);
CREATE TABLE send_attempts(job_id TEXT NOT NULL REFERENCES jobs(id) ON DELETE CASCADE, registration_id TEXT NOT NULL, attempt INTEGER NOT NULL, outcome TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(job_id,registration_id,attempt));
CREATE TABLE audit(id INTEGER PRIMARY KEY, actor_hash TEXT NOT NULL, operation TEXT NOT NULL, job_id TEXT, at INTEGER NOT NULL);
CREATE TABLE pairing(code_hash TEXT PRIMARY KEY, expires INTEGER NOT NULL);
CREATE TABLE limits(bucket TEXT PRIMARY KEY, count INTEGER NOT NULL, expires INTEGER NOT NULL);
CREATE TABLE analytics_cache(source_key TEXT NOT NULL, days INTEGER NOT NULL, snapshot TEXT NOT NULL, updated INTEGER NOT NULL, PRIMARY KEY(source_key,days));
CREATE TABLE presence_sessions(session_hash TEXT PRIMARY KEY, installation_hash TEXT NOT NULL, platform TEXT NOT NULL, version TEXT NOT NULL, seen INTEGER NOT NULL);
