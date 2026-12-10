CREATE TABLE healthy_pool (
 endpoint_id TEXT PRIMARY KEY,
 source_id TEXT NOT NULL,
 revision INTEGER NOT NULL,
 admitted_at INTEGER NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('HEALTHY','QUARANTINED')),
 failures INTEGER NOT NULL DEFAULT 0,
 changed_at INTEGER NOT NULL
);
CREATE TABLE healthy_pool_control (id INTEGER PRIMARY KEY CHECK(id=1), discovering INTEGER NOT NULL);
INSERT INTO healthy_pool_control VALUES(1,1);
