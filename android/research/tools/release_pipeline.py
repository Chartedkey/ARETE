"""Research release contracts. Live GitHub operations are in release_github.py."""

import base64
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

from renew_index import check_envelope, encode, read_json, renew

APP_ID = "io.github.chartedkey.arete.research"
KEY_ID = "research-index-1"
TRUST_NAME = "research-update-trust.json"
CHANNELS = ("test", "stable")
MAX_APK = 200 * 1024 * 1024
HEX64 = re.compile(r"[0-9a-f]{64}")
VERSION = re.compile(r"[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}")
COMMIT = re.compile(r"[0-9a-f]{40}")
SECRET = re.compile(rb"-----BEGIN (?:ENCRYPTED |RSA |EC |OPENSSH )?PRIVATE KEY-----|gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|AKIA[A-Z0-9]{16}")
FORBIDDEN_FILE = re.compile(r"(?i)(?:^|/)(?:[^/]*\.(?:p12|pfx|jks|keystore)|local\.properties|\.env)(?:$|/)")

def command(args, **options):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, **options).stdout


def load_trust(path):
    raw = Path(path).read_bytes()
    if not 0 < len(raw) <= 2048:
        raise ValueError("Invalid Research trust configuration size")
    trust = read_json(raw)
    if set(trust) != {"keyId", "metadataSpkiBase64", "apkCertificateSha256"} or trust["keyId"] != KEY_ID:
        raise ValueError("Invalid Research trust configuration")
    if not HEX64.fullmatch(trust["apkCertificateSha256"]):
        raise ValueError("Invalid APK certificate fingerprint")
    der = base64.b64decode(trust["metadataSpkiBase64"], validate=True)
    description = command(["openssl", "pkey", "-pubin", "-inform", "DER", "-text_pub", "-noout"], input=der)
    if b"ASN1 OID: prime256v1" not in description:
        raise ValueError("Research metadata key is not P-256")
    return raw, trust, der


def validate_request(channel, version, code, commit):
    if channel not in CHANNELS or not VERSION.fullmatch(version) or not COMMIT.fullmatch(commit):
        raise ValueError("Invalid Research channel, version or source commit")
    if type(code) is not int or not 1 <= code <= 2_100_000_000:
        raise ValueError("Invalid versionCode")


def release_tag(channel, version):
    return f"research-{channel}-v{version}"


def asset_name(version):
    return f"ARETE-Research-{version}.apk"


def asset_url(channel, version):
    return f"https://github.com/Chartedkey/ARETE/releases/download/{release_tag(channel, version)}/{asset_name(version)}"


def sha256_file(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def audit_dependencies(inventory, policy):
    approved = read_json(Path(policy).read_bytes())
    allowed = approved["dependencies"]
    actual = set(Path(inventory).read_text().splitlines())
    if not actual or not actual <= set(allowed):
        raise ValueError("Unreviewed release dependencies: " + ", ".join(sorted(actual - set(allowed))))
    if any(not entry["license"] or not entry["source"].startswith("https://") for entry in allowed.values()):
        raise ValueError("Incomplete dependency license review")
    if any(re.search(r"samsung|health[-_.]?sensor|garmin|fitbit|coros", item, re.I) for item in actual):
        raise ValueError("A vendor SDK is present in the release inventory")


def known_secrets():
    material = []
    for name in ("RESEARCH_APK_STORE_B64", "RESEARCH_APK_STORE_PASSWORD",
                 "RESEARCH_METADATA_KEY_B64", "RESEARCH_METADATA_KEY_PASSWORD", "GH_TOKEN"):
        value = os.getenv(name)
        if value and len(value) >= 12:
            material.append(value.encode())
            if name.endswith("_B64"):
                material.append(base64.b64decode(value, validate=True))
    return material


def reject_secret(data, material):
    if SECRET.search(data) or any(secret in data for secret in material):
        raise ValueError("Secret material detected in a release input")


def apk_checks(path, version, code, trust_path, tools, policy):
    raw_trust, trust, _ = load_trust(trust_path)
    size = path.stat().st_size
    if not 0 < size <= MAX_APK or path.name != asset_name(version):
        raise ValueError("Invalid APK size or name")
    material = known_secrets()
    overlap = max((512, *(len(secret) for secret in material)))
    with zipfile.ZipFile(path) as archive:
        entries = archive.infolist()
        if len(entries) != len({entry.filename for entry in entries}) or sum(e.file_size for e in entries) > MAX_APK * 4:
            raise ValueError("Unexpected APK ZIP layout")
        if archive.read("assets/" + TRUST_NAME) != raw_trust:
            raise ValueError("Packaged trust does not match the reviewed public configuration")
        if not archive.read("assets/third-party-notices.txt") or b"Apache License" not in archive.read("assets/third-party-apache-2.0.txt"):
            raise ValueError("APK is missing the reviewed dependency notices")
        for entry in entries:
            if FORBIDDEN_FILE.search(entry.filename) or re.search(r"(?i)samsung|health.sensor", entry.filename):
                raise ValueError("Forbidden material in APK")
            with archive.open(entry) as stream:
                window = b""
                while chunk := stream.read(1024 * 1024):
                    combined = window + chunk
                    reject_secret(combined, material)
                    if b"Lio/github/chartedkey/arete/research/update/UpdateOfferTest;" in combined:
                        raise ValueError("Test code found in APK")
                    window = combined[-overlap:]

    info = command([str(tools / "aapt"), "dump", "badging", str(path)]).decode()
    package = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", info, re.M)
    if not package or package.groups() != (APP_ID, str(code), version) or "application-debuggable" in info:
        raise ValueError("Unexpected APK package, version or debug flag")
    sdk = re.search(r"^sdkVersion:'(\d+)'$", info, re.M)
    if not sdk or sdk[1] != "28":
        raise ValueError("Unexpected APK minSdk")
    permissions = set(re.findall(r"^uses-permission(?:-sdk-\d+)?: name='([^']+)'", info, re.M))
    reviewed_permissions = set(read_json(Path(policy).read_bytes())["permissions"])
    if not permissions <= reviewed_permissions:
        raise ValueError("Unreviewed Android permissions: " + ", ".join(sorted(permissions - reviewed_permissions)))
    verify = command([str(tools / "apksigner"), "verify", "--verbose", "--print-certs", str(path)]).decode()
    signers = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]+)$", verify, re.M)
    if [signer.lower() for signer in signers] != [trust["apkCertificateSha256"]]:
        raise ValueError("APK does not match the permanent signer pin")
    return {"size": size, "sha256": sha256_file(path), "signer": signers[0].lower(), "minSdk": int(sdk[1])}


def secret_file(path, name):
    value = base64.b64decode(os.environ[name], validate=True)
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "wb") as stream:
        stream.write(value)


def sign_apk(unsigned, output, tools, policy, trust, version, code):
    with tempfile.TemporaryDirectory(prefix="arete-sign-") as directory:
        key = Path(directory) / "apk.p12"
        secret_file(key, "RESEARCH_APK_STORE_B64")
        aligned = Path(directory) / "aligned.apk"
        command([str(tools / "zipalign"), "-P", "16", "-f", "4", str(unsigned), str(aligned)])
        command([str(tools / "apksigner"), "sign", "--ks", str(key), "--ks-type", "PKCS12",
                 "--ks-key-alias", "arete-research", "--ks-pass", "env:RESEARCH_APK_STORE_PASSWORD",
                 "--key-pass", "env:RESEARCH_APK_STORE_PASSWORD", "--v4-signing-enabled", "false",
                 "--out", str(output), str(aligned)])
    return apk_checks(output, version, code, trust, tools, policy)


def utc(now):
    return now.astimezone(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def make_payload(entry, sequence, now):
    return {
        "schemaVersion": 1, "applicationId": APP_ID, "channel": entry["channel"],
        "versionName": entry["version"], "versionCode": entry["code"], "sourceCommit": entry["commit"],
        "feedSequence": sequence, "issuedAt": utc(now), "expiresAt": utc(now + timedelta(days=30)),
        "publishedAt": entry["publishedAt"], "byteSize": entry["size"], "sha256": entry["sha256"],
        "apkSignerSha256": entry["signer"], "minSdk": entry["minSdk"],
        "artifact": {"id": f"research/{entry['channel']}/{entry['code']}", "uri": asset_url(entry["channel"], entry["version"])},
        "releaseNotes": {"ru": entry["notes"]},
    }


def verify_index(raw, public):
    with tempfile.TemporaryDirectory() as directory:
        return check_envelope(raw, KEY_ID, public, hashlib.sha256(public).hexdigest(), Path(directory))


def sign_index(payload, public):
    body = json.dumps(payload, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode()
    with tempfile.TemporaryDirectory(prefix="arete-index-key-") as directory:
        key = Path(directory) / "metadata.pem"
        secret_file(key, "RESEARCH_METADATA_KEY_B64")
        signature = command(["openssl", "dgst", "-sha256", "-sign", str(key),
                             "-passin", "env:RESEARCH_METADATA_KEY_PASSWORD"], input=body)
    raw = json.dumps({"envelopeVersion": 1, "keyId": KEY_ID, "payloadBase64Url": encode(body),
                      "signatureBase64Url": encode(signature)}, separators=(",", ":")).encode() + b"\n"
    if verify_index(raw, public) != payload:
        raise ValueError("Signed index disagrees with source payload")
    return raw


def plan_release(ledger, entry):
    code = str(entry["code"])
    if code in ledger:
        old = ledger[code]
        if any(old[k] != entry[k] for k in ("channel", "version", "code", "commit", "notes")):
            raise ValueError("versionCode is already reserved for another release")
        return old
    if any(item["state"] != "published" for item in ledger.values()):
        raise ValueError("Finish the reserved release before starting another")
    if entry["code"] <= max(map(int, ledger), default=0):
        raise ValueError("versionCode must increase across both channels")
    if any(item["channel"] == entry["channel"] and item["version"] == entry["version"] for item in ledger.values()):
        raise ValueError("Release tag is already reserved")
    return {**entry, "state": "reserved"}


def deliver(log, releases, entry, apk, public, now):
    """The log saves atomically and compares its branch head on every write."""
    old = plan_release(log.ledger, entry)
    code, channel = str(old["code"]), old["channel"]
    current = log.index(channel)
    previous = checked_index(log, channel, public) if current else None
    if not previous and any(row["channel"] == channel and row["state"] == "published" for row in log.ledger.values()):
        raise ValueError("Published channel has no index")
    if code not in log.ledger:
        log.ledger[code] = old
        log.save("Reserve Research versionCode " + code)
    if old["state"] == "published":
        releases.verify_public(old)
        return
    release_id = releases.ensure_draft_and_asset(old, apk)
    published_at = releases.publish_and_verify(old, release_id)
    ready = {**old, "publishedAt": published_at, "state": "published"}
    sequence = previous["feedSequence"] + 1 if previous else 1
    log.set_index(channel, sign_index(make_payload(ready, sequence, max(now, datetime.fromisoformat(published_at))), public))
    log.ledger[code] = ready
    log.save("Announce verified Research versionCode " + code)


def checked_index(log, channel, public):
    value = verify_index(log.index(channel), public)
    record = log.ledger.get(str(value.get("versionCode")))
    if not record or record["state"] != "published" or record["channel"] != channel:
        raise ValueError("Index does not belong to this channel's published ledger")
    expected = make_payload(record, value["feedSequence"], datetime.fromisoformat(value["issuedAt"]))
    if value != expected:
        raise ValueError("Signed index does not match the release ledger")
    return value


def renew_due(log, releases, public, now):
    failures = []
    for channel in CHANNELS:
        try:
            renew_channel(log, releases, public, now, channel)
        except (ValueError, KeyError) as failure:
            # One expired or damaged channel must not prevent renewal of the other.
            failures.append(f"{channel}: {failure}")
        except subprocess.CalledProcessError:
            failures.append(f"{channel}: cryptographic or APK verification failed")
    if failures:
        raise ValueError("Index renewal failed: " + " | ".join(failures))


def renew_channel(log, releases, public, now, channel):
    raw = log.index(channel)
    if not raw:
        if any(row["state"] == "published" and row["channel"] == channel for row in log.ledger.values()):
            raise ValueError("Published channel has no index")
        return
    value = checked_index(log, channel, public)
    if datetime.fromisoformat(value["expiresAt"]) - now > timedelta(days=7):
        return
    releases.verify_public(log.ledger[str(value["versionCode"])])
    private = base64.b64decode(os.environ["RESEARCH_METADATA_KEY_B64"], validate=True)
    result = renew(raw, channel, KEY_ID, public, hashlib.sha256(public).hexdigest(), private, now)
    log.set_index(channel, result)
    log.save("Renew verified Research " + channel + " index")
