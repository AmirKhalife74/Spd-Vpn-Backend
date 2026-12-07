CREATE TABLE probe_health (
    source_id TEXT NOT NULL,
    endpoint_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    checked_at INTEGER NOT NULL,
    valid_until INTEGER NOT NULL,
    reason TEXT NOT NULL,
    score INTEGER NOT NULL CHECK(score BETWEEN 0 AND 100),
    latency_ms INTEGER,
    bytes_per_second INTEGER,
    successful_samples INTEGER,
    address TEXT NOT NULL,
    PRIMARY KEY(source_id,endpoint_id),
    FOREIGN KEY(source_id,endpoint_id) REFERENCES source_profiles(source_id,endpoint_id)
);
CREATE INDEX probe_health_valid_until ON probe_health(valid_until);
