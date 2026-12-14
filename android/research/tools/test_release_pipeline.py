import base64
from datetime import datetime, timedelta, timezone
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from release_github import IndexRepository
from release_pipeline import (asset_name, checked_index, deliver, plan_release, renew_due,
                              reject_secret, validate_request)


def entry(code=1, version="0.1.0", channel="test"):
    return dict(code=code, version=version, channel=channel, commit="a" * 40, notes="Синтетический выпуск",
                size=42, sha256="b" * 64, signer="c" * 64, minSdk=28)


class MemoryIndex:
    def __init__(self):
        self.ledger = {}
        self.indices = {}
        self.saves = []
        self.interrupt = False

    def index(self, channel):
        return self.indices.get(channel)

    def set_index(self, channel, raw):
        if self.interrupt:
            self.interrupt = False
            raise RuntimeError("Simulated interruption after publication")
        self.indices[channel] = raw

    def save(self, message):
        self.saves.append(message)


class FixtureReleases:
    def __init__(self, published_at):
        self.publish_count = 0
        self.drafts = {}
        self.published = {}
        self.published_at = published_at

    def ensure_draft_and_asset(self, record, apk):
        self.drafts.setdefault(record["code"], (apk, record["sha256"]))
        assert self.drafts[record["code"]][1] == record["sha256"]
        return record["code"]

    def publish_and_verify(self, record, release_id):
        assert release_id == record["code"]
        if record["code"] not in self.published:
            self.published[record["code"]] = self.drafts[record["code"]]
            self.publish_count += 1
        self.verify_public(record)
        return self.published_at

    def verify_public(self, record):
        if self.published[record["code"]][1] != record["sha256"]:
            raise ValueError("Fixture integrity failure")


class PipelineTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        key = self.folder / "metadata.pem"
        env = patch.dict(os.environ, {"RESEARCH_METADATA_KEY_PASSWORD": "fixture-password", "GH_TOKEN": "fixture"})
        env.start()
        self.addCleanup(env.stop)
        subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                        "-aes-256-cbc", "-pass", "env:RESEARCH_METADATA_KEY_PASSWORD", "-out", str(key)], check=True)
        self.public = subprocess.check_output(["openssl", "pkey", "-in", str(key), "-pubout",
                                               "-passin", "env:RESEARCH_METADATA_KEY_PASSWORD", "-outform", "DER"])
        os.environ["RESEARCH_METADATA_KEY_B64"] = base64.b64encode(key.read_bytes()).decode()
        self.now = datetime(2026, 12, 13, tzinfo=timezone.utc)

    def test_secret_markers_and_known_values_are_rejected(self):
        for value in (b"-----BEGIN ENCRYPTED PRIVATE KEY-----", b"prefix fixture-password suffix"):
            with self.assertRaises(ValueError):
                reject_secret(value, [b"fixture-password"])
        reject_secret(b"ordinary release notes", [b"fixture-password"])

    def test_version_codes_are_shared_and_invalid_channels_fail(self):
        with self.assertRaises(ValueError):
            validate_request("development", "0.1.0", 1, "a" * 40)
        first = plan_release({}, entry())
        ledger = {"1": first}
        with self.assertRaises(ValueError):
            plan_release(ledger, entry(1, "0.1.1", "stable"))
        with self.assertRaises(ValueError):
            plan_release(ledger, entry(2, "0.1.1"))
        ledger["1"]["state"] = "published"
        self.assertEqual(plan_release(ledger, entry(2, "0.1.1", "stable"))["state"], "reserved")

    def test_resume_after_publication_updates_index_once_and_renews_without_an_apk(self):
        log = MemoryIndex()
        releases = FixtureReleases("2026-12-13T00:00:00Z")
        log.interrupt = True
        with self.assertRaises(RuntimeError):
            deliver(log, releases, entry(), "first.apk", self.public, self.now)
        self.assertIsNone(log.index("test"))
        self.assertEqual(log.ledger["1"]["state"], "reserved")
        deliver(log, releases, entry(), "unused-retry.apk", self.public, self.now)
        deliver(log, releases, entry(), "unused-retry.apk", self.public, self.now)
        self.assertEqual(releases.publish_count, 1)
        self.assertEqual(releases.published[1][0], "first.apk")
        self.assertEqual(checked_index(log, "test", self.public)["feedSequence"], 1)
        deliver(log, releases, entry(2, "0.1.1", "stable"), "second.apk", self.public, self.now)
        renew_due(log, releases, self.public, self.now + timedelta(days=24))
        self.assertEqual(releases.publish_count, 2)
        for channel in ("test", "stable"):
            self.assertEqual(checked_index(log, channel, self.public)["feedSequence"], 2)

    def test_renewal_refuses_an_altered_public_apk(self):
        log = MemoryIndex()
        releases = FixtureReleases("2026-12-13T00:00:00Z")
        deliver(log, releases, entry(), asset_name("0.1.0"), self.public, self.now)
        deliver(log, releases, entry(2, "0.1.1", "stable"), asset_name("0.1.1"), self.public, self.now)
        original = log.index("test")
        releases.published[1] = ("mutated.apk", "a" * 64)
        with self.assertRaises(ValueError):
            renew_due(log, releases, self.public, self.now + timedelta(days=24))
        self.assertEqual(log.index("test"), original)
        self.assertEqual(checked_index(log, "stable", self.public)["feedSequence"], 2)

    def test_stale_index_writer_cannot_replace_newer_commit(self):
        remote = self.folder / "index.git"
        subprocess.run(["git", "init", "--quiet", "--bare", str(remote)], check=True)
        origin = str(remote)
        seed = IndexRepository(self.folder / "seed", origin)
        seed.save("Initialize fixture ledger")
        adding = IndexRepository(self.folder / "release", origin)
        renewing = IndexRepository(self.folder / "renew", origin)
        adding.ledger["1"] = plan_release({}, entry())
        adding.save("Reserve fixture release")
        renewing.set_index("test", b"stale fixture bytes")
        with self.assertRaises(RuntimeError):
            renewing.save("Do not publish stale index")
        fetched = IndexRepository(self.folder / "current", origin)
        self.assertIsNone(fetched.index("test"))
        self.assertEqual(fetched.ledger["1"]["state"], "reserved")


if __name__ == "__main__":
    unittest.main()
