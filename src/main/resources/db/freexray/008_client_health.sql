CREATE TABLE client_health_reports (
 receipt_hash TEXT NOT NULL,
 endpoint_id TEXT NOT NULL,
 revision INTEGER NOT NULL,
 outcome TEXT NOT NULL,
 received_at INTEGER NOT NULL,
 latency_ms INTEGER,
 duration_seconds INTEGER NOT NULL,
 upload_bytes INTEGER NOT NULL,
 download_bytes INTEGER NOT NULL,
 network_type TEXT NOT NULL,
 failure_code TEXT,
 PRIMARY KEY(receipt_hash,outcome)
);
CREATE INDEX client_health_endpoint ON client_health_reports(endpoint_id,revision,received_at);
CREATE INDEX client_health_time ON client_health_reports(received_at);
