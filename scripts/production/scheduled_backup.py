"""Schedule rolling AntiBot backups and isolated recovery rehearsals on the Docker host."""

import argparse
from contextlib import contextmanager
from datetime import datetime, time, timedelta, timezone
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
from types import SimpleNamespace
from zoneinfo import ZoneInfo

from protection_rehearsal import rehearse
from state import (ARCHIVE_FILES, SESSION_SNAPSHOT, atomic_json, database_container, digest, docker,
                   online_postgres_dump, private_file, psql, sync_directory, verified_manifest)


MINSK = ZoneInfo("Europe/Minsk")
MIN_FREE = 512 * 1024 * 1024
STAMP = "%Y%m%dT%H%M%SZ"
ARCHIVE_NAME = re.compile(r"archive-([0-9]{8}T[0-9]{6}Z)")
ARCHIVE_CONTENTS = ARCHIVE_FILES | {"manifest.json", "restore-verified.json"}
BACKUP_CODES = {"VERIFIED", "LOW_DISK", "SOURCE_UNAVAILABLE", "POSTGRES_FAILED", "MTPROTO_FAILED",
                "INTEGRITY_FAILED", "INTERRUPTED"}
RESTORE_CODES = {"VERIFIED", "RESTORE_FAILED", "INTERRUPTED"}


class JobFailure(RuntimeError):
    pass


def now():
    return datetime.now(timezone.utc)


def record(root, job, stamp, state):
    atomic_json(root / (job + ".json"), {"at": int(stamp.timestamp()), "state": state})


def attempt(root, job):
    path = root / (job + ".json")
    if private_file(path):
        try:
            value = json.loads(path.read_text(encoding="utf-8"))
            allowed = BACKUP_CODES if job == "backup" else RESTORE_CODES
            if isinstance(value["at"], int) and value["at"] > 0 and value["state"] in allowed | {"RUNNING"}:
                return value["at"], value["state"]
        except (OSError, ValueError, KeyError, TypeError):
            pass
    return 0, "UNKNOWN"


def archives(root):
    items = []
    for path in root.iterdir():
        name = ARCHIVE_NAME.fullmatch(path.name)
        if name and path.is_dir() and not path.is_symlink() and path.stat().st_uid == os.getuid() and not path.stat().st_mode & 0o077:
            try:
                items.append((datetime.strptime(name[1], STAMP).replace(tzinfo=timezone.utc), path))
            except ValueError:
                continue
    return sorted(items, reverse=True)


def verification(path):
    marker = path / "restore-verified.json"
    if not private_file(marker):
        return 0
    try:
        value = json.loads(marker.read_text(encoding="utf-8"))
        if isinstance(value, dict) and value.get("result") == "PASS" and value.get("manifest_sha256") == digest(path / "manifest.json"):
            return int(value.get("verified_at", marker.stat().st_mtime))
    except (OSError, ValueError, TypeError):
        pass
    return 0


def valid_manifest(path):
    try:
        return verified_manifest(path)
    except (OSError, ValueError, RuntimeError, TypeError):
        return None


def latest_valid(items):
    for _, path in items:
        metadata = valid_manifest(path)
        if metadata is not None:
            return path, metadata
    return None, None


def retained(items, stamp, last_good, last_rehearsed):
    day = stamp.astimezone(MINSK).date()
    start = day - timedelta(days=6)
    weekly_start = start - timedelta(days=start.weekday(), weeks=4)
    keep = {last_good, last_rehearsed}
    seen_days, seen_weeks = set(), set()
    for created, path in items:
        local_day = created.astimezone(MINSK).date()
        if local_day >= start and local_day not in seen_days:
            keep.add(path)
            seen_days.add(local_day)
        elif weekly_start <= local_day < start:
            week = local_day.isocalendar()[:2]
            if week not in seen_weeks and len(seen_weeks) < 4:
                keep.add(path)
                seen_weeks.add(week)
    return keep


def rotate(root, stamp):
    items = archives(root)
    last_good, _ = latest_valid(items)
    if last_good is None:
        return 0
    rehearsed = [(verification(path), path) for _, path in items]
    latest = next((path for at, path in sorted(rehearsed, reverse=True) if at and valid_manifest(path)), None)
    keep = retained(items, stamp, last_good, latest)
    removed = 0
    for created, path in items:
        if path in keep or path.parent != root or path.is_symlink():
            continue
        children = list(path.iterdir())
        if any(child.name not in ARCHIVE_CONTENTS or not private_file(child) for child in children):
            continue
        try:
            manifest = json.loads((path / "manifest.json").read_text(encoding="utf-8"))
            if not isinstance(manifest, dict) or manifest.get("format") != 2 or manifest.get("created_at") != int(created.timestamp()):
                continue
        except (OSError, ValueError):
            continue
        for child in children:
            child.unlink()
        path.rmdir()
        removed += 1
    if removed:
        sync_directory(root)
    return removed


def image(container):
    return docker("inspect", "--format", "{{.Config.Image}}", container, operation="AntiBot image identity").decode().strip()


def worker(args):
    running = docker("ps", "-q", "--filter", f"label=com.docker.compose.project={args.project}",
                     "--filter", "label=com.docker.compose.service=app", operation="AntiBot worker identity").split()
    on_volume = docker("ps", "-q", "--filter", f"volume={args.mtproto_volume}", operation="MTProto volume identity").split()
    if len(running) != 1 or running != on_volume or not re.fullmatch(rb"[0-9a-f]{12,64}", running[0]):
        raise RuntimeError("expected one AntiBot worker on the expected MTProto volume")
    return running[0].decode("ascii")


def backup(args):
    try:
        db = database_container(args)
        app = worker(args)
        size = int(psql(db, "antibot", "select pg_database_size(current_database())"))
    except (RuntimeError, ValueError):
        raise JobFailure("SOURCE_UNAVAILABLE") from None
    if shutil.disk_usage(args.root).free < MIN_FREE + 2 * size:
        raise JobFailure("LOW_DISK")
    with tempfile.TemporaryDirectory(prefix=".pending-", dir=args.root) as temporary:
        draft = Path(temporary) / "archive"
        draft.mkdir(mode=0o700)
        try:
            metadata = online_postgres_dump(db, draft / "antibot.dump")
        except (RuntimeError, ValueError, KeyError):
            raise JobFailure("POSTGRES_FAILED") from None
        try:
            with (draft / "moderator.session").open("xb") as output:
                docker("exec", app, "/opt/mtproto/bin/python", "-I", "-c", SESSION_SNAPSHOT,
                       "/var/lib/antibot/mtproto", stdout=output, timeout=30, operation="online SQLite backup")
                output.flush()
                os.fsync(output.fileno())
            if worker(args) != app:
                raise RuntimeError("worker changed during snapshot")
        except RuntimeError:
            raise JobFailure("MTPROTO_FAILED") from None
        stamp = now()
        atomic_json(draft / "manifest.json", {"format": 2, "created_at": int(stamp.timestamp()),
                                             "database": metadata, "sha256": {name: digest(draft / name) for name in ARCHIVE_FILES}})
        if not valid_manifest(draft):
            raise JobFailure("INTEGRITY_FAILED")
        target = args.root / ("archive-" + stamp.strftime(STAMP))
        draft.rename(target)
        sync_directory(args.root)
    print("ONLINE_POSTGRES_SQLITE_BACKUP=PASS", flush=True)


def recover(args):
    path, manifest = latest_valid(archives(args.root))
    if path is None or shutil.disk_usage(args.root).free < MIN_FREE:
        raise JobFailure("RESTORE_FAILED")
    db = image(database_container(args))
    app = image(worker(args))
    for role, value in (("postgres", db), ("app", app)):
        if not re.fullmatch(r"telegram-antibot-" + role + r":[0-9A-Za-z._-]+", value):
            raise JobFailure("RESTORE_FAILED")
    version = manifest["database"]["flyway"][-1][0]
    rehearse(SimpleNamespace(folder=path, db=db, candidate=app, previous=None, version=version))


def run_job(args, job, operation):
    start = now()
    record(args.root, job, start, "RUNNING")
    try:
        operation(args)
    except (OSError, RuntimeError, ValueError, KeyError, TypeError) as ex:
        state = str(ex) if isinstance(ex, JobFailure) else ("INTEGRITY_FAILED" if job == "backup" else "RESTORE_FAILED")
        record(args.root, job, now(), state)
        print(f"{job}: {state}", file=sys.stderr, flush=True)
        return False
    record(args.root, job, now(), "VERIFIED")
    return True


def due(stamp, previous, state, job):
    local = stamp.astimezone(MINSK)
    day = local.date()
    if job == "backup":
        cutoff = datetime.combine(day, time(3, 10), MINSK)
        if local < cutoff:
            cutoff -= timedelta(days=1)
        retry = 3600
    else:
        sunday = day - timedelta(days=(local.weekday() + 1) % 7)
        cutoff = datetime.combine(sunday, time(5, 40), MINSK)
        if local < cutoff:
            cutoff -= timedelta(weeks=1)
        retry = 6 * 3600
    return previous < cutoff.timestamp() or (state != "VERIFIED" and stamp.timestamp() - previous >= retry)


@contextmanager
def locked(root):
    import fcntl
    fd = os.open(root / ".job.lock", os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "rb+") as guard:
        try:
            fcntl.flock(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            yield False
            return
        yield True


def tick(args):
    from publish_backup_health import publish
    okay = True
    for job, operation in (("backup", backup), ("restore", recover)):
        previous, state = attempt(args.root, job)
        if state == "RUNNING":
            record(args.root, job, now(), "INTERRUPTED")
            okay = False
        elif due(now(), previous, state, job):
            completed = run_job(args, job, operation)
            okay &= completed
            if job == "backup" and completed:
                print("ROTATED=" + str(rotate(args.root, now())))
    publish(args.root, args.project, scheduled=True)
    return okay


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("tick", "backup", "rehearse", "verify"))
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--project", required=True)
    parser.add_argument("--postgres-volume", default="telegram-antibot-production-postgres")
    parser.add_argument("--mtproto-volume", default="telegram-antibot-production-mtproto")
    args = parser.parse_args()
    os.umask(0o077)
    for value in (args.project, args.postgres_volume, args.mtproto_volume):
        if not re.fullmatch(r"telegram-antibot-production[-a-z0-9]+", value):
            parser.error("select the dedicated AntiBot production project and volumes")
    if args.root != args.root.resolve() or not args.root.is_dir() or args.root.stat().st_uid != os.getuid() or args.root.stat().st_mode & 0o077:
        parser.error("select the canonical private backup directory owned by the operator")
    with locked(args.root) as acquired:
        if not acquired:
            return 0 if args.action == "tick" else 1
        if args.action == "tick":
            return 0 if tick(args) else 1
        if args.action == "backup":
            if not run_job(args, "backup", backup):
                return 1
            print("ROTATED=" + str(rotate(args.root, now())))
        elif args.action == "rehearse":
            return 0 if run_job(args, "restore", recover) else 1
        else:
            path, _ = latest_valid(archives(args.root))
            if path is None:
                raise RuntimeError("no verified backup")
            print("LATEST_ARCHIVE=VERIFIED")
        return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, ValueError, KeyError):
        sys.exit("AntiBot backup operation failed")
