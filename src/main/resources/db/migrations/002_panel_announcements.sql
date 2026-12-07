CREATE TABLE IF NOT EXISTS panel_announcements (
    id TEXT PRIMARY KEY NOT NULL,
    document TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    enabled INTEGER NOT NULL CHECK (enabled IN (0, 1)),
    deleted_at INTEGER,
    CHECK (deleted_at IS NULL OR enabled = 0)
);
CREATE UNIQUE INDEX IF NOT EXISTS panel_announcements_one_enabled
    ON panel_announcements(enabled) WHERE enabled = 1;
CREATE INDEX IF NOT EXISTS panel_announcements_history
    ON panel_announcements(created_at DESC) WHERE deleted_at IS NULL;
CREATE TABLE IF NOT EXISTS panel_announcement_state (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    last_publication_at INTEGER,
    last_push_row INTEGER
);
