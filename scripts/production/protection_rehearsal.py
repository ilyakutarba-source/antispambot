"""Restore an AntiBot backup in disposable offline containers and exercise both images."""

import argparse
import os
import re
import secrets
import sqlite3
import sys
import tempfile
import time
from contextlib import closing
from pathlib import Path

from state import atomic_json, audit, digest, docker, verified_manifest


def wait_for(check, seconds, operation):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            check()
            return
        except RuntimeError:
            time.sleep(2)
    raise RuntimeError(f"{operation} did not become ready")


def rehearse(args):
    manifest = verified_manifest(args.folder)
    stamp = "antibot-rehearsal-" + secrets.token_hex(5)
    db = stamp + "-db"
    candidates = []
    tables = manifest["database"]["counts"]
    with tempfile.TemporaryDirectory(prefix="antibot-restore-", dir=args.folder.parent) as temporary:
        isolated = Path(temporary)
        with closing(sqlite3.connect((args.folder / "moderator.session").resolve().as_uri() + "?mode=ro", uri=True)) as source:
            with closing(sqlite3.connect(isolated / "snapshot.session")) as restored:
                source.backup(restored)
                if (restored.execute("pragma quick_check").fetchone() != ("ok",)
                        or not restored.execute("select exists(select 1 from sessions where length(auth_key)=256)").fetchone()[0]):
                    raise RuntimeError("isolated session restore failed")
        credential = secrets.token_hex(24)
        env = isolated / "env"
        env.write_text(f"POSTGRES_DB=antibot\nPOSTGRES_USER=postgres\nPOSTGRES_PASSWORD={credential}\n"
                       f"APP_DB_PASSWORD={credential}\nDB_URL=jdbc:postgresql://{db}:5432/antibot\n"
                       f"DB_USER=antibot\nDB_PASSWORD={credential}\n"
                       "TELEGRAM_ENABLED=false\nMTPROTO_ENABLED=false\nWORKERS_ENABLED=false\n", encoding="ascii")
        docker("network", "create", "--internal", stamp, operation="create isolated restore network")
        try:
            docker("run", "-d", "--pull=never", "--name", db, "--network", stamp, "--env-file", str(env),
                   "--tmpfs", "/var/lib/postgresql/data:rw,nosuid,nodev,size=512m", "--memory", "512m",
                   args.db, operation="start isolated PostgreSQL")

            def postgres_ready():
                docker("exec", db, "pg_isready", "-q", "-h", "127.0.0.1", "-U", "postgres", "-d", "antibot",
                       operation="isolated PostgreSQL readiness")

            wait_for(postgres_ready, 45, "PostgreSQL")
            with (args.folder / "antibot.dump").open("rb") as archive:
                docker("exec", "-i", db, "pg_restore", "-U", "postgres", "-d", "antibot", "--role=antibot",
                       "--no-owner", "--no-privileges", "--single-transaction", "--exit-on-error", stdin=archive,
                       operation="restore PostgreSQL dump")
            if audit(db, "antibot", tables) != manifest["database"]:
                raise RuntimeError("restored PostgreSQL differs from the backup manifest")
            for role, image in (("new", args.candidate), ("previous", args.previous)):
                if image is None:
                    continue
                app = stamp + "-" + role
                docker("run", "-d", "--pull=never", "--name", app, "--network", stamp, "--env-file", str(env),
                       "--read-only", "--tmpfs", "/tmp", "--memory", "640m", image, operation="start isolated " + role + " application")
                candidates.append(app)
                wait_for(lambda: docker("exec", app, "curl", "--silent", "--fail", "--max-time", "3",
                                        "http://127.0.0.1:8080/actuator/health", operation="isolated healthcheck"),
                         90, role + " application")
                docker("rm", "-f", app, operation="remove isolated " + role + " application")
                candidates.remove(app)
            checked = audit(db, "antibot", tables)
            counts = {key: value for key, value in checked["counts"].items() if key != "flyway_schema_history"}
            for key, value in counts.items():
                if value != manifest["database"]["counts"][key]:
                    raise RuntimeError("migration changed restored working rows")
            if checked["flyway"][-1][0] != args.version:
                raise RuntimeError("candidate Flyway version was not applied")
        finally:
            for name in candidates + [db]:
                try:
                    docker("rm", "-f", name, operation="remove isolated rehearsal container")
                except RuntimeError:
                    pass
            docker("network", "rm", stamp, operation="remove isolated rehearsal network")
    atomic_json(args.folder / "restore-verified.json", {
        "manifest_sha256": digest(args.folder / "manifest.json"), "result": "PASS", "verified_at": int(time.time())})
    print("ISOLATED_POSTGRES_SQLITE_FLYWAY_ROLLBACK=PASS" if args.previous else "ISOLATED_POSTGRES_SQLITE_RESTORE=PASS")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", type=Path, required=True)
    parser.add_argument("--db", required=True)
    parser.add_argument("--candidate", required=True)
    parser.add_argument("--previous")
    parser.add_argument("--version", required=True)
    args = parser.parse_args()
    for image, name in ((args.db, "postgres"), (args.candidate, "app"), (args.previous, "app")):
        if image is not None and not re.fullmatch(r"telegram-antibot-" + name + r":[0-9A-Za-z._-]+", image):
            parser.error("select the locally loaded AntiBot images")
    os.umask(0o077)
    try:
        rehearse(args)
    except (RuntimeError, ValueError, OSError, KeyError) as error:
        print(str(error) if isinstance(error, RuntimeError) else "Isolated restore failed", file=sys.stderr)
        sys.exit(1)
