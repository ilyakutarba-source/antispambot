import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import scheduled_backup as job
from publish_backup_health import scheduled_metrics
from state import ARCHIVE_FILES, SESSION_SNAPSHOT, atomic_json, digest, verified_manifest


class ScheduledBackupTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.stamp = datetime(2026, 11, 22, 16, tzinfo=timezone.utc)
        mask = os.umask(0o077)
        self.addCleanup(os.umask, mask)

    def write_archive(self, stamp):
        folder = self.root / ("archive-" + stamp.strftime(job.STAMP))
        folder.mkdir(mode=0o700)
        for name in ARCHIVE_FILES:
            (folder / name).write_bytes(b"synthetic data")
        atomic_json(folder / "manifest.json", {"format": 2, "created_at": int(stamp.timestamp()),
                    "sha256": {name: digest(folder / name) for name in ARCHIVE_FILES}})
        return folder

    def test_retention_limits_daily_and_weekly_and_keeps_other_archives(self):
        folders = [self.write_archive(self.stamp - timedelta(days=i)) for i in range(45)]
        unrelated = self.root / "another-app"
        unrelated.mkdir()
        unusual = self.root / "archive-20200101T010000Z"
        unusual.mkdir(0o700)
        (unusual / "owner-note.txt").write_text("leave intact")
        alias = self.root / "archive-20200102T010000Z"
        alias.symlink_to(unrelated, target_is_directory=True)
        atomic_json(folders[-1] / "restore-verified.json", {
            "result": "PASS", "verified_at": 10, "manifest_sha256": digest(folders[-1] / "manifest.json")})
        self.assertGreater(job.rotate(self.root, self.stamp), 20)
        survivors = [path for path in folders if path.exists()]
        self.assertEqual(len(survivors), 12)
        self.assertTrue(all(path.exists() for path in folders[:7]))
        self.assertTrue(all(path.exists() for path in (folders[-1], unrelated, unusual, alias)))

    def test_due_times_in_minsk_and_retry_backoff(self):
        daily = self.stamp.replace(hour=0, minute=10)
        previous = int((daily - timedelta(days=1, minutes=-5)).timestamp())
        self.assertFalse(job.due(daily - timedelta(minutes=1), previous, "VERIFIED", "backup"))
        self.assertTrue(job.due(daily, previous, "VERIFIED", "backup"))
        self.assertFalse(job.due(daily, int(daily.timestamp()), "LOW_DISK", "backup"))
        self.assertTrue(job.due(daily + timedelta(hours=1), int(daily.timestamp()), "LOW_DISK", "backup"))
        weekly = daily.replace(hour=2, minute=40)
        previous = int((weekly - timedelta(days=7, minutes=-1)).timestamp())
        self.assertFalse(job.due(weekly - timedelta(minutes=1), previous, "VERIFIED", "restore"))
        self.assertTrue(job.due(weekly, previous, "VERIFIED", "restore"))

    def test_bad_attempt_preserves_last_good_metadata_and_recovers(self):
        previous = self.write_archive(self.stamp - timedelta(days=1))
        epoch = int(self.stamp.timestamp())
        atomic_json(previous / "restore-verified.json", {
            "result": "PASS", "verified_at": epoch - 60, "manifest_sha256": digest(previous / "manifest.json")})
        with patch("publish_backup_health.time.time", return_value=epoch), patch("scheduled_backup.now", return_value=self.stamp):
            self.assertFalse(job.run_job(SimpleNamespace(root=self.root), "backup", lambda _: self.fail_backup()))
            status = scheduled_metrics(self.root).split("\t")
            self.assertEqual(status[6:9], ["VERIFIED", "VERIFIED", "POSTGRES_FAILED"])
            self.assertEqual(int(status[2]), epoch - 86400)
            latest = self.write_archive(self.stamp)
            (latest / "moderator.session").write_bytes(b"corrupt")
            self.assertEqual(scheduled_metrics(self.root).split("\t")[6], "DAMAGED")
            (latest / "moderator.session").write_bytes(b"synthetic data")
            self.assertTrue(job.run_job(SimpleNamespace(root=self.root), "backup", lambda _: None))
            status = scheduled_metrics(self.root).split("\t")
            self.assertEqual(status[6:9], ["VERIFIED", "VERIFIED", "VERIFIED"])
            self.assertEqual(int(status[10]), epoch - 60)

    @staticmethod
    def fail_backup():
        raise job.JobFailure("POSTGRES_FAILED")

    def test_sqlite_snapshot_while_wal_writer_is_open(self):
        path = self.root / "moderator.session"
        with sqlite3.connect(path) as writer:
            writer.execute("pragma journal_mode=WAL")
            writer.execute("create table sessions(auth_key blob, label text)")
            writer.execute("insert into sessions values (zeroblob(256), 'committed')")
            writer.commit()
            writer.execute("update sessions set label='not committed'")
            result = subprocess.run([sys.executable, "-I", "-c", SESSION_SNAPSHOT, str(self.root)],
                                    capture_output=True, check=True, timeout=20)
            snapshot = self.root / "snapshot.session"
            snapshot.write_bytes(result.stdout)
            with sqlite3.connect(snapshot) as recovered:
                self.assertEqual(recovered.execute("pragma quick_check").fetchone()[0], "ok")
                self.assertEqual(recovered.execute("select label from sessions").fetchone()[0], "committed")
            self.assertEqual(writer.execute("select label from sessions").fetchone()[0], "not committed")

    def test_lock_prevents_concurrent_jobs(self):
        with job.locked(self.root) as first:
            with job.locked(self.root) as second:
                self.assertTrue(first)
                self.assertFalse(second)

    def test_private_archive_rejects_broad_permissions_and_tampering(self):
        folder = self.write_archive(self.stamp)
        self.assertEqual(verified_manifest(folder)["format"], 2)
        member = folder / "moderator.session"
        member.chmod(0o644)
        with self.assertRaises(RuntimeError):
            verified_manifest(folder)
        member.chmod(0o600)
        member.write_bytes(b"changed")
        with self.assertRaises(RuntimeError):
            verified_manifest(folder)
