CREATE TABLE free_xray_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    value TEXT NOT NULL,
    updated_by TEXT NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE collection_stage (
    run_id TEXT NOT NULL,
    source_id TEXT NOT NULL REFERENCES sources(id),
    endpoint_id TEXT NOT NULL REFERENCES endpoints(id),
    content_fingerprint TEXT NOT NULL,
    profile_secret TEXT NOT NULL,
    conflict INTEGER NOT NULL DEFAULT 0,
    row_count INTEGER NOT NULL DEFAULT 1,
    staged_at INTEGER NOT NULL,
    PRIMARY KEY(run_id, endpoint_id)
);
CREATE TABLE candidate_queue (
    source_id TEXT NOT NULL,
    endpoint_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    next_due INTEGER NOT NULL,
    lease_until INTEGER NOT NULL DEFAULT 0,
    previously_healthy INTEGER NOT NULL DEFAULT 0,
    attempted INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(source_id, endpoint_id),
    FOREIGN KEY(source_id, endpoint_id) REFERENCES source_profiles(source_id, endpoint_id)
);
CREATE INDEX candidate_queue_due ON candidate_queue(next_due, previously_healthy, attempted);
CREATE INDEX candidate_queue_endpoint_lease ON candidate_queue(endpoint_id, lease_until);
CREATE INDEX source_profiles_endpoint ON source_profiles(endpoint_id, present, expires_at);
INSERT INTO candidate_queue(source_id,endpoint_id,revision,next_due,previously_healthy,attempted)
SELECT p.source_id,p.endpoint_id,p.revision,
       COALESCE(h.checked_at+CASE WHEN h.score>0 THEN 300000 ELSE 120000 END,0),
       CASE WHEN h.score>0 THEN 1 ELSE 0 END,
       CASE WHEN h.checked_at IS NOT NULL THEN 1 ELSE 0 END
FROM source_profiles p LEFT JOIN probe_health h
ON h.source_id=p.source_id AND h.endpoint_id=p.endpoint_id AND h.revision=p.revision
WHERE p.present=1;
