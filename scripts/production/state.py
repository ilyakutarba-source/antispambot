"""Move AntiBot state between Docker hosts with the application stopped."""

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import select
import shutil
import stat
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from time import monotonic


TABLES = (
    "flyway_schema_history", "processed_updates", "chat_members", "chat_settings",
    "whitelist", "captcha_challenges", "message_signals", "spam_violations",
    "moderation_actions", "cleanup_runs", "cleanup_candidates",
)
ADVANCED_TABLES = TABLES + ("admin_setting", "admin_panel", "admin_event", "member_join_observation",
    "raid_state", "raid_signal", "user_report", "protection_rule", "sanction_history")
ARCHIVE_FILES = {"antibot.dump", "moderator.session"}


def audit_sql(tables):
    if set(tables) not in (set(TABLES), set(ADVANCED_TABLES)):
        raise RuntimeError("unknown backup audit table list")
    counts = ", ".join(f"'{table}', (select count(*) from {table})" for table in tables)
    return f"""
select json_build_object(
    'counts', json_build_object({counts}),
    'flyway', (select json_agg(json_build_array(version, checksum, success) order by installed_rank)
               from flyway_schema_history),
    'guard_indexes', (select count(*) from pg_index where indisunique and indisvalid
                      and indexrelid::regclass::text in ('captcha_active_user','cleanup_runs_active')),
    'candidate_foreign_key', exists(select 1 from pg_constraint where contype='f'
                                   and conrelid='cleanup_candidates'::regclass
                                   and confrelid='cleanup_runs'::regclass),
    'application_role', (select not rolsuper and not rolcreatedb and not rolcreaterole and rolcanlogin
                         from pg_roles where rolname='antibot')
)::text;
"""


SESSION_SNAPSHOT = """
import os, shutil, sqlite3, stat, sys, tempfile, time
from pathlib import Path
from contextlib import closing
folder = Path(sys.argv[1])
source = folder / 'moderator.session'
for path in (folder, source):
    info = path.lstat()
    if path.is_symlink() or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) & 0o077:
        raise SystemExit(1)
if not source.is_file():
    raise SystemExit(1)
os.umask(0o077)
deadline = time.monotonic() + 15
def progress(*_):
    if time.monotonic() > deadline:
        raise TimeoutError()
with tempfile.TemporaryDirectory() as work:
    target = Path(work) / 'session.sqlite'
    with closing(sqlite3.connect(source.as_uri() + '?mode=ro', uri=True, timeout=2)) as db:
        with closing(sqlite3.connect(target)) as snapshot:
            db.backup(snapshot, pages=32, progress=progress, sleep=0.1)
            if snapshot.execute('pragma quick_check').fetchone() != ('ok',):
                raise SystemExit(1)
            if not snapshot.execute('select exists (select 1 from sessions where length(auth_key)=256)').fetchone()[0]:
                raise SystemExit(1)
    with target.open('rb') as payload:
        shutil.copyfileobj(payload, sys.stdout.buffer)
"""
SESSION_RESTORE = """
import os, sqlite3, stat, sys, tempfile
from pathlib import Path
from contextlib import closing
folder = Path('/session')
info = folder.lstat()
if (not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid()
        or stat.S_IMODE(info.st_mode) & 0o077):
    raise SystemExit(1)
target = folder / 'moderator.session'
present = os.path.lexists(target)
if present and (sys.argv[1] != 'replace' or target.is_symlink() or not target.is_file()):
    raise SystemExit(1)
if any(os.path.lexists(str(target) + suffix) for suffix in ('-journal', '-wal', '-shm')):
    raise SystemExit(1)
os.umask(0o077)
fd, temporary = tempfile.mkstemp(prefix='.session-restore-', dir=folder)
try:
    with os.fdopen(fd, 'wb') as output:
        output.write(sys.stdin.buffer.read())
        output.flush()
        os.fsync(output.fileno())
    with closing(sqlite3.connect('file:' + temporary + '?mode=ro', uri=True)) as snapshot:
        if snapshot.execute('pragma quick_check').fetchone() != ('ok',):
            raise SystemExit(1)
        if not snapshot.execute('select exists (select 1 from sessions where length(auth_key)=256)').fetchone()[0]:
            raise SystemExit(1)
    if present:
        os.link(target, folder / ('moderator.session.previous-' + sys.argv[2]))
    os.replace(temporary, target)
finally:
    if os.path.exists(temporary):
        os.unlink(temporary)
"""


def run(command, *, operation, stdin=None, stdout=subprocess.PIPE, timeout=180):
    try:
        result = subprocess.run(command, stdin=stdin, stdout=stdout, stderr=subprocess.DEVNULL, check=False, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise RuntimeError(f"{operation} timed out") from None
    if result.returncode:
        raise RuntimeError(f"{operation} failed (exit {result.returncode})")
    return result.stdout or b""


def docker(*args, operation, **kwargs):
    return run(["docker", *args], operation=operation, **kwargs)


def psql(container, database, sql):
    return docker("exec", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                  "-d", database, "-c", sql, operation="PostgreSQL query")


def audit(container, database, tables=TABLES):
    return checked_audit(json.loads(psql(container, database, audit_sql(tables))))


def checked_audit(value):
    if (not value["application_role"] or value["guard_indexes"] != 2 or not value["candidate_foreign_key"]
            or not value["flyway"] or any(not migration[2] for migration in value["flyway"])):
        raise RuntimeError("PostgreSQL role, Flyway or constraints did not validate")
    return value


def private_directory(path):
    path.mkdir(mode=0o700)
    if os.name == "nt":
        identity = run(["whoami", "/user", "/fo", "csv", "/nh"], operation="Windows user SID")
        sid = next(csv.reader(identity.decode("ascii", errors="replace").splitlines()))[-1]
        if not re.fullmatch(r"S-1-[\d-]+", sid):
            raise RuntimeError("could not identify the Windows user")
        run(["icacls", str(path), "/inheritance:r", "/grant:r", f"*{sid}:(OI)(CI)F"],
            operation="restrict backup folder ACL")


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def atomic_json(path, value):
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            json.dump(value, output)
            output.flush()
            os.fsync(output.fileno())
            output.close()
            os.replace(temporary, path)
            if os.name == "posix":
                sync_directory(path.parent)
        finally:
            temporary.unlink(missing_ok=True)


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def verified_manifest(path):
    if path.is_symlink() or not path.is_dir() or (os.name != "nt" and path.stat().st_mode & 0o077):
        raise RuntimeError("backup folder must be private")
    manifest_path = path / "manifest.json"
    if not private_file(manifest_path):
        raise RuntimeError("invalid manifest path")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if not isinstance(manifest, dict):
        raise RuntimeError("invalid manifest data")
    expected = {1: ARCHIVE_FILES | {"settings.env"}, 2: ARCHIVE_FILES}.get(manifest.get("format"))
    if expected is None or set(manifest.get("sha256", ())) != expected:
        raise RuntimeError("unrecognized backup format")
    for name, checksum in manifest["sha256"].items():
        item = path / name
        if not private_file(item) or digest(item) != checksum:
            raise RuntimeError(f"checksum mismatch for {name}")
    return manifest


def private_file(path):
    if path.is_symlink() or not path.is_file():
        return False
    if os.name == "nt":
        return True
    info = path.stat()
    return info.st_uid == os.getuid() and not info.st_mode & 0o077


def postgres_dump(container, target, snapshot=None):
    with target.open("xb") as archive:
        docker("exec", container, "pg_dump", "-U", "postgres", "-d", "antibot", "--format=custom", "--no-owner",
               "--no-privileges", "--lock-wait-timeout=5s", *(("--snapshot=" + snapshot,) if snapshot else ()),
               stdout=archive, operation="PostgreSQL backup")
        archive.flush()
        os.fsync(archive.fileno())
    with target.open("rb") as archive:
        docker("exec", "-i", container, "pg_restore", "--list", stdin=archive,
               stdout=subprocess.DEVNULL, operation="PostgreSQL archive validation")


def online_postgres_dump(container, target):
    # Keep the exported snapshot open so the audit and pg_dump see the same rows.
    command = ["docker", "exec", "-i", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "antibot"]
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0) as session:
        try:
            sql = ("begin isolation level repeatable read read only;\nset local statement_timeout='15s';\n"
                   "set local idle_in_transaction_session_timeout='240s';\nselect pg_export_snapshot();\n" + audit_sql(ADVANCED_TABLES))
            session.stdin.write(sql.encode("ascii"))
            output = b""
            deadline = monotonic() + 25
            while output.count(b"\n") < 2 and len(output) < 32768:
                if not select.select([session.stdout], [], [], max(0, deadline - monotonic()))[0]:
                    break
                block = os.read(session.stdout.fileno(), 4096)
                if not block:
                    break
                output += block
            rows = output.splitlines()
            if len(rows) < 2 or not re.fullmatch(rb"[0-9A-Fa-f]{8}-[0-9A-Fa-f]{8}-[0-9]+", rows[0]):
                raise RuntimeError("PostgreSQL snapshot could not be exported")
            metadata = checked_audit(json.loads(rows[1]))
            postgres_dump(container, target, rows[0].decode("ascii"))
            return metadata
        finally:
            # EOF closes the transaction even if the dump failed.
            session.stdin.close()
            try:
                session.wait(timeout=5)
            except subprocess.TimeoutExpired:
                session.kill()
                session.wait()


def stopped_source(args):
    running = docker("ps", "-q", "--filter", f"label=com.docker.compose.project={args.project}",
                     "--filter", "label=com.docker.compose.service=app", operation="polling stop check")
    volume_users = docker("ps", "-q", "--filter", f"volume={args.mtproto_volume}",
                          operation="MTProto volume usage check")
    if running.strip() or volume_users.strip():
        raise RuntimeError("stop the application and all MTProto volume users first")


def database_container(args):
    for volume in (args.postgres_volume, args.mtproto_volume):
        docker("volume", "inspect", volume, "--format", "{{.Name}}", operation="volume identity check")
    ids = docker("ps", "-q", "--filter", f"label=com.docker.compose.project={args.project}",
                 "--filter", "label=com.docker.compose.service=db", operation="database identity check").split()
    if len(ids) != 1:
        raise RuntimeError("expected exactly one running database for the selected Compose project")
    container = ids[0].decode("ascii")
    mounts = json.loads(docker("inspect", "--format", "{{json .Mounts}}", container,
                               operation="database mount check"))
    if not any(m.get("Destination") == "/var/lib/postgresql/data" and m.get("Name") == args.postgres_volume
               for m in mounts):
        raise RuntimeError("database volume mismatch")
    return container


def session_job(args, source, *, restore=False, stamp=None, **kwargs):
    docker("run", "--rm", "--pull=never", "--network=none", "--read-only", "--tmpfs", "/tmp",
           "--cap-drop=ALL", "--security-opt=no-new-privileges", "-i",
           "--mount", f"type=volume,source={args.mtproto_volume},target=/session"
           + ("" if restore else ",readonly"),
           "--entrypoint", "/opt/mtproto/bin/python", args.app_image, "-I", "-c", source,
           *(("replace" if args.replace_session else "empty", stamp) if restore else ("/session",)),
           operation="SQLite session transfer", **kwargs)


def backup(args, container):
    if args.config.is_symlink() or not args.config.is_file():
        raise RuntimeError("select the private Compose environment file")
    metadata = audit(container, "antibot")
    free = shutil.disk_usage(args.folder.parent).free
    database_size = int(psql(container, "antibot", "select pg_database_size(current_database())"))
    if free < database_size + 64 * 1024 * 1024:
        raise RuntimeError("insufficient disk space for the protected backup")
    private_directory(args.folder)
    postgres_dump(container, args.folder / "antibot.dump")
    with (args.folder / "moderator.session").open("xb") as snapshot:
        session_job(args, SESSION_SNAPSHOT, stdout=snapshot)
    shutil.copyfile(args.config, args.folder / "settings.env")
    stopped_source(args)
    hashes = {name: digest(args.folder / name) for name in ("antibot.dump", "moderator.session", "settings.env")}
    manifest = {"format": 1, "sha256": hashes, "database": metadata}
    (args.folder / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    verified_manifest(args.folder)
    print("Backup verified")


def restore(args, container):
    manifest = verified_manifest(args.folder)
    tables = manifest["database"]["counts"]
    stamp = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S%f")
    staging = f"antibot_restore_{stamp}"
    previous = f"antibot_previous_{stamp}"
    docker("exec", container, "createdb", "-U", "postgres", "--owner=antibot", "--template=template0",
           staging, operation="create isolated restore database")
    psql(container, "postgres", f"revoke connect on database {staging} from public")
    with (args.folder / "antibot.dump").open("rb") as archive:
        docker("exec", "-i", container, "pg_restore", "-U", "postgres", "-d", staging, "--role=antibot",
               "--no-owner", "--no-privileges", "--single-transaction", "--exit-on-error",
               stdin=archive, stdout=subprocess.DEVNULL, operation="PostgreSQL restore")
    if audit(container, staging, tables) != manifest["database"]:
        raise RuntimeError("restored counts, Flyway versions or constraints differ from the manifest")
    docker("exec", container, "sh", "-ec",
           'export PGPASSWORD="$APP_DB_PASSWORD"; exec psql -XqAt -h 127.0.0.1 -U antibot -d "$1"'
           ' -c "select count(*) from flyway_schema_history"',
           "sh", staging, operation="verify the application role and password")
    stopped_source(args)
    with (args.folder / "moderator.session").open("rb") as snapshot:
        session_job(args, SESSION_RESTORE, restore=True, stamp=stamp, stdin=snapshot)
    psql(container, "postgres", f"begin; alter database antibot rename to {previous}; "
                                f"alter database {staging} rename to antibot; commit")
    if audit(container, "antibot", tables) != manifest["database"]:
        raise RuntimeError("post-restore verification failed")
    print(f"Restore verified. Retained database {previous}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("backup", "verify", "restore"))
    parser.add_argument("--folder", type=Path, required=True)
    parser.add_argument("--project")
    parser.add_argument("--postgres-volume")
    parser.add_argument("--mtproto-volume")
    parser.add_argument("--app-image")
    parser.add_argument("--config", type=Path)
    parser.add_argument("--replace-session", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    if args.action == "verify":
        verified_manifest(args.folder)
        print("Backup checksums verified")
        return
    for value in (args.project, args.postgres_volume, args.mtproto_volume):
        if not value or not re.fullmatch(r"telegram-antibot[-_a-z0-9]+", value):
            parser.error("select the dedicated telegram-antibot project and volumes")
    if not args.app_image or not args.app_image.startswith("telegram-antibot-app:"):
        parser.error("select a locally loaded AntiBot application image")
    if args.action == "backup" and not args.config:
        parser.error("--config is required for backups")
    stopped_source(args)
    container = database_container(args)
    if args.action == "backup":
        backup(args, container)
    else:
        restore(args, container)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, ValueError, KeyError) as error:
        print(str(error) if isinstance(error, RuntimeError) else "State transfer failed", file=sys.stderr)
        sys.exit(1)
