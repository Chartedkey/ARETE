"""Produce a Data Lab manifest after checking actual APK metadata and past releases."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

REPO = "Chartedkey/ARETE"
PACKAGE = "io.github.chartedkey.arete.datalab"
VERSION = r"(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})"


def main():
    if len(sys.argv) not in (2, 3) or (len(sys.argv) == 3 and sys.argv[2] != "--samsung-local"):
        raise SystemExit("Usage: release.py DIRECTORY [--samsung-local]")
    samsung = len(sys.argv) == 3
    if samsung and os.environ.get("GITHUB_ACTIONS") == "true":
        raise SystemExit("Samsung artifacts require an authorized local build")
    prefix = "data-lab-samsung-v" if samsung else "data-lab-v"
    min_sdk = 29 if samsung else 28
    tag_pattern = re.compile(prefix + VERSION)
    directory = Path(sys.argv[1])
    apk = directory / "arete-data-lab.apk"
    tag = os.environ["REQUESTED_TAG"]
    notes = os.environ["RELEASE_NOTES"]
    aapt = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/aapt2"
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True)
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    minimum = re.search(r"^(?:minSdkVersion|sdkVersion):'(\d+)'", badging, re.M)
    if not package or not minimum or package[1] != PACKAGE or int(minimum[1]) != min_sdk:
        raise SystemExit("Unexpected APK package or min SDK")
    code, name = int(package[2]), package[3]
    if not tag_pattern.fullmatch(tag) or tag != f"{prefix}{name}" or not 1 <= code <= 2_147_483_647:
        raise SystemExit("Tag does not match APK version")
    if len(notes.encode("utf-16-le")) // 2 > 8_000 or not notes.strip():
        raise SystemExit("Release notes are empty or too long")
    for page in json.loads((directory / "releases.json").read_text()):
        for release in page:
            previous_tag = release["tag_name"]
            if previous_tag == tag:
                raise SystemExit("Data Lab release already exists")
            if release["draft"] or release["prerelease"] or not tag_pattern.fullmatch(previous_tag):
                continue
            manifest_asset, = [asset for asset in release["assets"] if asset["name"] == "data-lab-update.json"]
            manifest = json.loads(subprocess.check_output(
                ["gh", "api", "-H", "Accept: application/octet-stream",
                 f"repos/{REPO}/releases/assets/{int(manifest_asset['id'])}"], text=True
            ))
            if manifest["applicationId"] != PACKAGE or manifest["schemaVersion"] != 1:
                raise SystemExit("Invalid manifest in a previous Data Lab release")
            if code <= manifest["versionCode"]:
                raise SystemExit("versionCode must increase within the Data Lab channel")
    size = apk.stat().st_size
    if not 0 < size <= 100 * 1024 * 1024:
        raise SystemExit("APK size is outside the updater limit")
    with apk.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    manifest = {
        "schemaVersion": 1,
        "applicationId": PACKAGE,
        "versionCode": code,
        "versionName": name,
        "releaseNotes": notes,
        "minSdk": int(minimum[1]),
        "apkUrl": f"https://github.com/{REPO}/releases/download/{tag}/{apk.name}",
        "byteSize": size,
        "sha256": digest,
    }
    (directory / "data-lab-update.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n")
    (directory / "arete-data-lab.apk.sha256").write_text(f"{digest}  {apk.name}\n")
    (directory / "notes.md").write_text(notes)


if __name__ == "__main__":
    main()
