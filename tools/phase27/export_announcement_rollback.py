"""Generate legacy panel JSON from protected, quiesced snapshot copies."""
import argparse
import json
import os
from pathlib import Path
import sqlite3


def open_snapshot(path):
    return sqlite3.connect(path.resolve(strict=True).as_uri() + "?mode=ro", uri=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("premium_snapshot", type=Path)
    parser.add_argument("operations_snapshot", type=Path)
    parser.add_argument("panel_snapshot", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()

    with open_snapshot(args.operations_snapshot) as db:
        unpublished = db.execute("SELECT count(*) FROM jobs WHERE test=0 AND published=0").fetchone()[0]
        unfinished = db.execute(
            "SELECT count(*) FROM targets WHERE state IN ('PENDING','SENDING','WAITING_PROVIDER')"
        ).fetchone()[0]
    if unpublished or unfinished:
        raise SystemExit("ROLLBACK_BLOCKED_UNFINISHED_PUSH_WORK")

    with open_snapshot(args.premium_snapshot) as db:
        records = db.execute(
            """SELECT id, document, enabled FROM panel_announcements
               WHERE deleted_at IS NULL ORDER BY created_at, rowid"""
        ).fetchall()

    announcements = []
    for record_id, document, enabled in records:
        item = json.loads(document)
        if item["id"] != record_id:
            raise SystemExit("ROLLBACK_BLOCKED_ANNOUNCEMENT_ID_MISMATCH")
        item["enabled"] = bool(enabled)
        announcements.append(item)
    active_slots = sum(item["enabled"] for item in announcements)
    if active_slots > 1:
        raise SystemExit("ROLLBACK_BLOCKED_MULTIPLE_ANNOUNCEMENT_SLOTS")

    panel = json.loads(args.panel_snapshot.read_text(encoding="utf-8"))
    panel["announcements"] = announcements
    contents = json.dumps(panel, ensure_ascii=False, indent=2) + "\n"
    fd = os.open(args.output, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as output:
        output.write(contents)
    print(json.dumps({"exportedAnnouncements": len(announcements), "enabledSlots": active_slots}))


if __name__ == "__main__":
    main()
