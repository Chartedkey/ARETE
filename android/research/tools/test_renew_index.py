import hashlib
import json
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from renew_index import check_envelope, encode, renew


class RenewalTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.work = Path(directory.name)
        self.now = datetime(2026, 12, 13, tzinfo=timezone.utc)
        self.env = patch.dict(os.environ, {"RESEARCH_METADATA_KEY_PASSWORD": "synthetic-test"})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.private_path = self.work / "fixture.pem"
        subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                        "-aes-256-cbc", "-pass", "env:RESEARCH_METADATA_KEY_PASSWORD", "-out", str(self.private_path)],
                       check=True, stdout=subprocess.DEVNULL)
        self.public = subprocess.check_output(["openssl", "pkey", "-in", str(self.private_path), "-pubout",
                                               "-passin", "env:RESEARCH_METADATA_KEY_PASSWORD", "-outform", "DER"])
        self.pin = hashlib.sha256(self.public).hexdigest()
        self.current = {
            "schemaVersion": 1, "applicationId": "io.github.chartedkey.arete.research", "channel": "test",
            "versionName": "0.2.0", "versionCode": 2, "sourceCommit": "a" * 40, "feedSequence": 71,
            "issuedAt": "2026-11-20T20:00:00Z", "expiresAt": "2026-12-17T20:00:00Z", "publishedAt": "2026-11-19T20:00:00Z",
            "byteSize": 1000, "sha256": "b" * 64, "apkSignerSha256": "c" * 64, "minSdk": 28,
            "artifact": {"id": "research/test/2", "uri": "https://github.com/Chartedkey/ARETE/releases/download/research-test-v0.2.0/ARETE-Research-0.2.0.apk"},
            "releaseNotes": {"ru": "Проверка синтетического индекса"},
        }

    def envelope(self, index):
        payload = json.dumps(index).encode()
        signature = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", str(self.private_path),
                                             "-passin", "env:RESEARCH_METADATA_KEY_PASSWORD"], input=payload)
        return dict(envelopeVersion=1, keyId="fixture", payloadBase64Url=encode(payload), signatureBase64Url=encode(signature))

    def apply(self, envelope, channel="test", pin=None, now=None):
        return renew(json.dumps(envelope).encode(), channel, "fixture", self.public, pin or self.pin,
                     self.private_path.read_bytes(), now or self.now)

    def test_only_sequence_and_validity_change(self):
        renewed = self.apply(self.envelope(self.current))
        payload = check_envelope(renewed, "fixture", self.public, self.pin, self.work)
        self.assertEqual(payload, dict(self.current, feedSequence=72, issuedAt="2026-12-13T00:00:00Z",
                                       expiresAt="2027-01-12T00:00:00Z"))

    def test_expired_index_and_wrong_channel_are_rejected(self):
        with self.assertRaises(ValueError):
            self.apply(self.envelope(self.current), now=self.now + timedelta(days=10))
        with self.assertRaises(ValueError):
            self.apply(self.envelope(self.current), channel="stable")

    def test_tampering_and_unapproved_key_are_rejected(self):
        original = self.envelope(self.current)
        with self.assertRaises(ValueError):
            self.apply(original, pin="0" * 64)
        forged = dict(original, payloadBase64Url=encode(json.dumps(dict(self.current, versionCode=3)).encode()))
        with self.assertRaises(subprocess.CalledProcessError):
            self.apply(forged)


if __name__ == "__main__":
    unittest.main()
