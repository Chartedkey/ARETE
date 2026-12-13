#!/usr/bin/env bash
# Builds and verifies synthetic APKs without a GitHub token or publication.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
tools="${ANDROID_HOME:?}/build-tools/35.0.0"
gradle="${RESEARCH_DRY_GRADLE:-./gradlew}"
export RESEARCH_APK_STORE_PASSWORD=$(openssl rand -hex 18)
export RESEARCH_METADATA_KEY_PASSWORD=$(openssl rand -hex 18)
keytool -genkeypair -storetype PKCS12 -keystore "$work/fixture.p12" -alias arete-research -keyalg RSA \
  -keysize 3072 -validity 30 -dname 'CN=ARETE Synthetic Fixture' -storepass:env RESEARCH_APK_STORE_PASSWORD
keytool -exportcert -storetype PKCS12 -keystore "$work/fixture.p12" -alias arete-research \
  -file "$work/cert.der" -storepass:env RESEARCH_APK_STORE_PASSWORD
keytool -genkeypair -storetype PKCS12 -keystore "$work/wrong.p12" -alias arete-research -keyalg RSA \
  -keysize 3072 -validity 30 -dname 'CN=ARETE Wrong Fixture' -storepass:env RESEARCH_APK_STORE_PASSWORD
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:prime256v1 -aes-256-cbc \
  -pass env:RESEARCH_METADATA_KEY_PASSWORD -out "$work/key.pem"
openssl pkey -in "$work/key.pem" -passin env:RESEARCH_METADATA_KEY_PASSWORD -pubout -outform DER -out "$work/spki.der"
export RESEARCH_APK_STORE_B64=$(base64 < "$work/fixture.p12" | tr -d '\n')
export RESEARCH_METADATA_KEY_B64=$(base64 < "$work/key.pem" | tr -d '\n')
# Neither the separately encrypted synthetic keys nor their passwords go to Gradle.
build() {
  env -u RESEARCH_APK_STORE_B64 -u RESEARCH_APK_STORE_PASSWORD -u RESEARCH_METADATA_KEY_B64 \
    -u RESEARCH_METADATA_KEY_PASSWORD "$gradle" "$@"
}
for key in cert.der spki.der; do test -s "$work/$key"; done
mkdir -m 700 "$work/fixture-assets"
python3 - "$work" <<'PY'
import base64
import hashlib
import json
from pathlib import Path
import sys
root = Path(sys.argv[1])
(root / "fixture-assets" / "research-update-trust.json").write_text(json.dumps({
    "keyId": "research-index-1",
    "metadataSpkiBase64": base64.b64encode((root / "spki.der").read_bytes()).decode(),
    "apkCertificateSha256": hashlib.sha256((root / "cert.der").read_bytes()).hexdigest(),
}))
PY
for code in 1 2; do
  version="0.1.$((code - 1))"
  channel=test
  if test "$code" = 2; then channel=stable; fi
  build --no-daemon "-PresearchFixtureAssets=$work/fixture-assets" "-PresearchVersionCode=$code" \
    "-PresearchVersionName=$version" "-PresearchUpdateChannel=$channel" :app:assembleReleaseFixture
  cp app/build/outputs/apk/releaseFixture/app-releaseFixture-unsigned.apk "$work/unsigned-$code.apk"
done
build --no-daemon :app:researchReleaseDependencies
# The normal production build may never acquire the fixture input.
if ! test -f app/release-trust/research-update-trust.json; then
  if build --no-daemon "-PresearchFixtureAssets=$work/fixture-assets" :app:preReleaseBuild > "$work/guard.log" 2>&1; then exit 1; fi
  grep -F 'Release requires the approved public Research trust configuration' "$work/guard.log"
fi
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=tools python3 - "$work" "$tools" <<'PY'
import base64
from datetime import datetime, timedelta, timezone
import os
from pathlib import Path
import sys
from release_pipeline import (asset_name, audit_dependencies, deliver, load_trust, renew_due, sign_apk)
from test_release_pipeline import FixtureReleases, MemoryIndex, entry

work, tools = map(Path, sys.argv[1:])
trust = work / "fixture-assets" / "research-update-trust.json"
_, _, public = load_trust(trust)
policy = Path("tools/release_policy.json")
audit_dependencies("app/build/reports/research-release/dependencies.txt", policy)
log = MemoryIndex()
now = datetime(2026, 12, 13, tzinfo=timezone.utc)
remote = FixtureReleases("2026-12-13T00:00:00Z")
for code, channel in ((1, "test"), (2, "stable")):
    version = f"0.1.{code - 1}"
    signed = work / asset_name(version)
    receipt = sign_apk(work / f"unsigned-{code}.apk", signed, tools, policy, trust, version, code)
    deliver(log, remote, dict(entry(code, version, channel), **receipt), signed, public, now)
    print(f"Verified signed APK {version} versionCode={code} channel={channel} sha256={receipt['sha256']}")
for channel in ("test", "stable"):
    (work / f"{channel}.json").write_bytes(log.index(channel))
renew_due(log, remote, public, now + timedelta(days=24))
assert remote.publish_count == 2
for channel in ("test", "stable"):
    (work / f"{channel}-renewed.json").write_bytes(log.index(channel))
wrong = work / "wrong-signer"
wrong.mkdir()
os.environ["RESEARCH_APK_STORE_B64"] = base64.b64encode((work / "wrong.p12").read_bytes()).decode()
try:
    sign_apk(work / "unsigned-1.apk", wrong / asset_name("0.1.0"), tools, policy, trust, "0.1.0", 1)
except ValueError as failure:
    assert "permanent signer pin" in str(failure), failure
    print("Unexpected APK signer rejected")
else:
    raise AssertionError("Unexpected APK signer was accepted")
PY
export ARETE_DRY_INDEX_DIR="$work"
build --no-daemon :update:testDebugUnitTest --tests '*ReleaseFixtureProtocolTest'

# Exercise production packaging only in an isolated source copy.
python3 - "$work" <<'PY'
from pathlib import Path
import base64
import json
import shutil
import subprocess
import sys
root = Path(sys.argv[1])
project = root / "production-check"
shutil.copytree(Path.cwd(), project, ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin", "__pycache__", "local.properties"))
release = project / "app" / "release-trust"
release.mkdir(exist_ok=True)
trust = json.loads((root / "fixture-assets" / "research-update-trust.json").read_text())
trust["apkCertificateSha256"] = "0" * 64
# Use a distinct synthetic public key in the isolated production build and discard its private half.
private = subprocess.check_output(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1"])
public = subprocess.check_output(["openssl", "pkey", "-pubout", "-outform", "DER"], input=private)
trust["metadataSpkiBase64"] = base64.b64encode(public).decode()
(release / "research-update-trust.json").write_text(json.dumps(trust))
PY
(
  cd "$work/production-check"
  build --no-daemon "-PresearchFixtureAssets=$work/fixture-assets" :app:assembleRelease
)
python3 - "$work" <<'PY'
from pathlib import Path
import sys
import zipfile
root = Path(sys.argv[1])
project = root / "production-check"
with zipfile.ZipFile(project / "app/build/outputs/apk/release/app-release-unsigned.apk") as apk:
    installed = apk.read("assets/research-update-trust.json")
    assert installed == (project / "app/release-trust/research-update-trust.json").read_bytes()
    assert installed != (root / "fixture-assets" / "research-update-trust.json").read_bytes()
print("Production packaging ignores the separate signed-APK fixture trust file")
PY
