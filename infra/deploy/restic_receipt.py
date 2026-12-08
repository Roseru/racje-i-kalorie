"""Emit a compact receipt from Restic without paths or credentials."""

import hashlib
import json
import re
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path


def main() -> None:
    action, value = sys.argv[1:]
    if action == "upload":
        summaries = []
        for line in sys.stdin:
            event = json.loads(line)
            if event.get("message_type") == "summary":
                summaries.append(event)
        if len(summaries) != 1:
            sys.exit("Restic did not produce exactly one backup summary.")
        snapshot_id = summaries[0].get("snapshot_id", "")
        if not re.fullmatch(r"[a-f0-9]{8,64}", snapshot_id):
            sys.exit("Restic did not confirm a snapshot ID.")
        manifest_sha256 = hashlib.sha256(Path(value).read_bytes()).hexdigest()
        print(json.dumps({"snapshot_id": snapshot_id, "manifest_sha256": manifest_sha256}))
        return

    snapshots = json.load(sys.stdin)
    if not snapshots:
        sys.exit("No matching complete offsite snapshots found.")
    latest = max(snapshots, key=lambda row: datetime.fromisoformat(row["time"]))
    last_backup = datetime.fromisoformat(latest["time"])
    age = datetime.now(timezone.utc) - last_backup
    print(json.dumps({"snapshot_id": latest["id"], "time": latest["time"]}))
    if not timedelta() <= age <= timedelta(hours=int(value)):
        sys.exit("Latest offsite backup is outside the permitted age.")


if __name__ == "__main__":
    main()
