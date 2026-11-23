"""Publish non-secret backup status to a running AntiBot container."""

import argparse
import re
import shutil
import subprocess
import time
from pathlib import Path

from backup_health import metrics


WRITER = '''
import os, sys, tempfile
from pathlib import Path
folder = Path('/var/lib/antibot/mtproto')
with tempfile.NamedTemporaryFile(dir=folder, prefix='.backup-status-', delete=False) as report:
    report.write(sys.stdin.buffer.read(512))
    report.flush()
    os.fsync(report.fileno())
os.replace(report.name, folder / 'backup-health.tsv')
'''


def scheduled_metrics(root):
    from scheduled_backup import archives, attempt, latest_valid, valid_manifest, verification

    checked = int(time.time())
    items = archives(root)
    latest, manifest = latest_valid(items)
    integrity = "MISSING" if not items else "VERIFIED" if latest == items[0][1] else "DAMAGED"
    created = min(checked, int(manifest.get("created_at", latest.stat().st_mtime))) if latest else 0
    pg_size = (latest / "antibot.dump").stat().st_size if latest else 0
    session_size = (latest / "moderator.session").stat().st_size if latest else 0
    free = shutil.disk_usage(root).free
    last_restore = 0
    candidates = sorted(((verification(path), path) for _, path in items), reverse=True)
    for verified, path in candidates:
        if 0 < verified <= checked and (path == latest or valid_manifest(path)):
            last_restore = verified
            break
    _, rehearsal = attempt(root, "restore")
    restore = "UNVERIFIED" if last_restore == 0 else "STALE" if checked - last_restore > 8 * 86400 else "VERIFIED"
    if rehearsal in ("RESTORE_FAILED", "INTERRUPTED"):
        restore = "RESTORE_FAILED"
    last_attempt, outcome = attempt(root, "backup")
    if outcome == "RUNNING":
        outcome = "INTERRUPTED"
    return "\t".join(map(str, (2, checked, created, pg_size, session_size, free, integrity, restore,
                               outcome, last_attempt, last_restore)))


def publish(root, project, scheduled=False):
    if scheduled:
        status = scheduled_metrics(root)
    else:
        backups = [p / "backup" for prefix in ("telegram-antibot-panel.", "telegram-antibot-advanced.")
                   for p in root.glob(prefix + "*") if p.is_dir() and not p.is_symlink() and (p / "backup").exists()]
        latest = max(backups, key=lambda p: p.stat().st_mtime, default=root / "missing-antibot-backup")
        status = metrics(latest)
    selection = subprocess.run(["docker", "ps", "-q", "--filter", f"label=com.docker.compose.project={project}",
                                "--filter", "label=com.docker.compose.service=app"], capture_output=True, check=True, timeout=15)
    matches = selection.stdout.decode("ascii").split()
    if len(matches) != 1 or not re.fullmatch(r"[a-f0-9]{12,64}", matches[0]):
        raise RuntimeError("exactly one AntiBot worker is required")
    subprocess.run(["docker", "exec", "-i", matches[0], "python3", "-c", WRITER], input=(status + "\n").encode("ascii"),
                   capture_output=True, check=True, timeout=15)
    print("Backup health published")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--project", required=True)
    parser.add_argument("--scheduled", action="store_true")
    args = parser.parse_args()
    if not re.fullmatch(r"telegram-antibot-production[-a-z0-9]+", args.project):
        parser.error("select the production AntiBot project")
    try:
        publish(args.root, args.project, args.scheduled)
    except (ValueError, OSError, RuntimeError, subprocess.SubprocessError):
        parser.exit(1, "Backup health publication failed\n")
