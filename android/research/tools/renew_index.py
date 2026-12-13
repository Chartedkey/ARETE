"""Produce a signed Research index with only its sequence and validity changed."""

import argparse
import base64
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

LIMIT = 48 * 1024
FIELDS = {
    "schemaVersion", "applicationId", "channel", "versionName", "versionCode", "sourceCommit",
    "feedSequence", "issuedAt", "expiresAt", "publishedAt", "byteSize", "sha256", "apkSignerSha256",
    "minSdk", "artifact", "releaseNotes",
}


def read_json(raw):
    def unique(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            raise ValueError("JSON contains duplicate keys")
        return result

    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique)


def encode(raw):
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def decode(value):
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]+", value):
        raise ValueError("Invalid Base64URL")
    raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    if encode(raw) != value:
        raise ValueError("Noncanonical Base64URL")
    return raw


def check_envelope(raw, key_id, public_der, expected_pin, work_dir):
    if not (0 < len(raw) <= LIMIT):
        raise ValueError("Invalid envelope size")
    if hashlib.sha256(public_der).hexdigest() != expected_pin:
        raise ValueError("Public key fingerprint does not match approved pin")
    envelope = read_json(raw)
    if set(envelope) != {"envelopeVersion", "keyId", "payloadBase64Url", "signatureBase64Url"}:
        raise ValueError("Invalid envelope fields")
    if type(envelope["envelopeVersion"]) is not int or envelope["envelopeVersion"] != 1 or envelope["keyId"] != key_id:
        raise ValueError("Unknown schema or signing key")
    payload = decode(envelope["payloadBase64Url"])
    signature = decode(envelope["signatureBase64Url"])
    if not payload or not (0 < len(signature) <= 80):
        raise ValueError("Invalid payload or ECDSA signature size")
    public_path = work_dir / "approved-spki.der"
    signature_path = work_dir / "index.sig"
    public_path.write_bytes(public_der)
    signature_path.write_bytes(signature)
    subprocess.run(
        ["openssl", "dgst", "-sha256", "-verify", str(public_path), "-keyform", "DER", "-signature", str(signature_path)],
        input=payload, stdout=subprocess.DEVNULL, check=True,
    )
    return read_json(payload)


def instant(value):
    if not isinstance(value, str) or not value.endswith("Z"):
        raise ValueError("Expected UTC timestamp")
    return datetime.fromisoformat(value)


def integer(value, minimum, maximum):
    return type(value) is int and minimum <= value <= maximum


def renewed_payload(previous, channel, now):
    if set(previous) != FIELDS or type(previous["schemaVersion"]) is not int or previous["schemaVersion"] != 1:
        raise ValueError("Invalid index schema")
    if previous["applicationId"] != "io.github.chartedkey.arete.research" or previous["channel"] != channel:
        raise ValueError("Index package or channel mismatch")
    version, code, sequence = (previous[field] for field in ("versionName", "versionCode", "feedSequence"))
    if not isinstance(version, str) or len(version) > 48 or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?", version):
        raise ValueError("Invalid version name")
    if not integer(code, 1, 2_100_000_000) or not integer(sequence, 1, 2**63 - 2):
        raise ValueError("Version code or sequence is out of range")
    if not integer(previous["minSdk"], 1, 1000) or not integer(previous["byteSize"], 1, 200 * 1024 * 1024):
        raise ValueError("Invalid artifact size or API level")
    for field, length in (("sourceCommit", 40), ("sha256", 64), ("apkSignerSha256", 64)):
        if not isinstance(previous[field], str) or not re.fullmatch(rf"[0-9a-f]{{{length}}}", previous[field]):
            raise ValueError("Invalid digest")
    uri = f"https://github.com/Chartedkey/ARETE/releases/download/research-{channel}-v{version}/ARETE-Research-{version}.apk"
    if previous["artifact"] != {"id": f"research/{channel}/{code}", "uri": uri}:
        raise ValueError("Unexpected release artifact")
    notes = previous["releaseNotes"]
    if (not isinstance(notes, dict) or set(notes) != {"ru"} or not isinstance(notes["ru"], str)
            or not 1 <= len(notes["ru"].encode("utf-16-le")) // 2 <= 4000
            or any((ord(char) < 32 or 127 <= ord(char) <= 159) and char not in "\n\t" for char in notes["ru"])):
        raise ValueError("Invalid release notes")
    issued, expiry, published = (instant(previous[field]) for field in ("issuedAt", "expiresAt", "publishedAt"))
    if not (published <= issued < now < expiry <= issued + timedelta(days=30)):
        raise ValueError("Current index must be valid, already issued and not expired")
    next_expiry = now + timedelta(days=30)
    if next_expiry <= expiry:
        raise ValueError("New expiry must extend the current validity")
    return dict(previous, feedSequence=sequence + 1, issuedAt=now.isoformat().replace("+00:00", "Z"),
                expiresAt=next_expiry.isoformat().replace("+00:00", "Z"))


def renew(raw, channel, key_id, public_der, expected_pin, private_pem, now):
    with tempfile.TemporaryDirectory(prefix="research-renew-") as directory:
        work = Path(directory)
        previous = check_envelope(raw, key_id, public_der, expected_pin, work)
        next_index = renewed_payload(previous, channel, now)
        payload = json.dumps(next_index, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
        key_path = work / "metadata-key.pem"
        # The temporary directory is owner-only. Keep the key file owner-only as well.
        with os.fdopen(os.open(key_path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600), "wb") as handle:
            handle.write(private_pem)
        signature = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", str(key_path), "-passin", "env:RESEARCH_METADATA_KEY_PASSWORD"],
            input=payload, stdout=subprocess.PIPE, check=True,
        ).stdout
        envelope = json.dumps({"envelopeVersion": 1, "keyId": key_id, "payloadBase64Url": encode(payload),
                               "signatureBase64Url": encode(signature)}, separators=(",", ":")).encode("utf-8") + b"\n"
        verified = check_envelope(envelope, key_id, public_der, expected_pin, work)
        if verified != next_index:
            raise ValueError("Renewed index verification failed")
        return envelope


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("channel", choices=("test", "stable"))
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    arguments = parser.parse_args()
    with arguments.source.open("rb") as source:
        raw = source.read(LIMIT + 1)
    result = renew(
        raw, arguments.channel, os.environ["RESEARCH_METADATA_KEY_ID"],
        base64.b64decode(os.environ["RESEARCH_METADATA_SPKI_B64"], validate=True),
        os.environ["RESEARCH_METADATA_SPKI_SHA256"],
        base64.b64decode(os.environ["RESEARCH_METADATA_KEY_B64"], validate=True),
        datetime.now(timezone.utc).replace(microsecond=0),
    )
    with arguments.output.open("xb") as destination:
        destination.write(result)


if __name__ == "__main__":
    main()
