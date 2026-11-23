"""Publish sanitized metadata for an existing protected AntiBot backup."""

import argparse
import json
import shutil
import time
from pathlib import Path

from state import digest, verified_manifest


def metrics(folder):
    now = int(time.time())
    free = shutil.disk_usage(folder.parent).free
    pg = folder / "antibot.dump"
    session = folder / "moderator.session"
    restored = "UNVERIFIED"
    try:
        verified_manifest(folder)
        status = "VERIFIED"
        created = int((folder / "manifest.json").stat().st_mtime)
        marker = folder / "restore-verified.json"
        if marker.is_file() and not marker.is_symlink():
            record = json.loads(marker.read_text(encoding="utf-8"))
            if record.get("manifest_sha256") == digest(folder / "manifest.json") and record.get("result") == "PASS":
                restored = "VERIFIED"
    except (OSError, ValueError, KeyError, RuntimeError):
        status = "DAMAGED" if folder.exists() else "MISSING"
        created = 0
    pg_size = pg.stat().st_size if status == "VERIFIED" else 0
    session_size = session.stat().st_size if status == "VERIFIED" else 0
    return f"1\t{now}\t{created}\t{pg_size}\t{session_size}\t{free}\t{status}\t{restored}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", required=True, type=Path)
    args = parser.parse_args()
    try:
        print(metrics(args.folder))
    except (ValueError, OSError):
        parser.exit(1, "Backup metadata unavailable\n")
