"""Live Research publishing. Network writes require the separately armed workflow."""

import argparse
import base64
from datetime import datetime, timezone
from http.client import HTTPException, HTTPSConnection
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, build_opener

from release_pipeline import (CHANNELS, MAX_APK, apk_checks, asset_name, asset_url, audit_dependencies,
                              deliver, known_secrets, load_trust, plan_release, reject_secret, release_tag, renew_due,
                              sign_apk, sign_index, validate_request)
from renew_index import read_json

REPO = "Chartedkey/ARETE"
BRANCH = "research-update-index"
LEDGER = "release-ledger.json"
REF = "refs/heads/" + BRANCH


def gh(*arguments, body=None, output=subprocess.PIPE):
    if body is not None:
        arguments += ("--input", "-")
    result = subprocess.run(["gh", *arguments], input=None if body is None else json.dumps(body).encode(),
                            stdout=output, stderr=subprocess.PIPE)
    if result.returncode:
        # Never reproduce authentication diagnostics, redirect URLs or signed asset tokens.
        raise RuntimeError(f"GitHub operation failed ({arguments[0]}, exit {result.returncode})")
    return result.stdout


def check_recovery_artifact(reserved, receipt):
    if any(reserved[key] != receipt[key] for key in ("size", "sha256", "signer", "minSdk")):
        raise ValueError("Rebuilt APK differs from the reserved signed artifact. Recovery stopped before upload.")


class IndexRepository:
    def __init__(self, path, remote=f"https://github.com/{REPO}.git"):
        self.path = path
        self.path.mkdir()
        self.git("init", "--quiet", "-b", BRANCH)
        self.git("remote", "add", "origin", remote)
        head = self.git("ls-remote", "--refs", "origin", REF, authenticated=True).decode().split()
        if head:
            self.git("fetch", "--no-tags", "--depth=1", "origin", REF, authenticated=True)
            self.git("checkout", "--quiet", "-B", BRANCH, "FETCH_HEAD")
        else:
            self.git("symbolic-ref", "HEAD", REF)
        state = self.path / LEDGER
        self.ledger = read_json(state.read_bytes()) if state.exists() else {}
        if not isinstance(self.ledger, dict) or (head and not state.exists()):
            raise ValueError("The index branch must have a version ledger")
        for code, entry in self.ledger.items():
            validate_request(entry["channel"], entry["version"], entry["code"], entry["commit"])
            if code != str(entry["code"]) or entry["state"] not in {"reserved", "published"}:
                raise ValueError("Invalid Research ledger")
        self.git("config", "user.name", "github-actions[bot]")
        self.git("config", "user.email", "41898282+github-actions[bot]@users.noreply.github.com")

    def git(self, *args, authenticated=False):
        env = os.environ.copy()
        if authenticated:
            credential = base64.b64encode(("x-access-token:" + env["GH_TOKEN"]).encode()).decode()
            env.update(GIT_CONFIG_COUNT="1", GIT_CONFIG_KEY_0="http.https://github.com/.extraheader",
                       GIT_CONFIG_VALUE_0="AUTHORIZATION: basic " + credential, GIT_TERMINAL_PROMPT="0")
        result = subprocess.run(["git", "-C", str(self.path), *args], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if result.returncode:
            raise RuntimeError(f"Index Git operation failed ({args[0]}). Check main-only access and fast-forward branch policy.")
        return result.stdout

    def index(self, channel):
        file = self.path / f"{channel}.json"
        return file.read_bytes() if file.exists() else None

    def set_index(self, channel, raw):
        if channel not in CHANNELS:
            raise ValueError("Unknown index channel")
        (self.path / f"{channel}.json").write_bytes(raw)

    def save(self, message):
        (self.path / LEDGER).write_text(json.dumps(self.ledger, indent=2, sort_keys=True) + "\n")
        for filename in (LEDGER, *(f"{channel}.json" for channel in CHANNELS)):
            if (self.path / filename).exists():
                self.git("add", "--", filename)
        self.git("commit", "--quiet", "-m", message)
        # A concurrent modification must fail rather than replacing another signed index.
        self.git("push", "origin", "HEAD:" + REF, authenticated=True)


class GitHubAssetRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        target = urlsplit(newurl)
        if (target.scheme != "https" or target.netloc not in {"release-assets.githubusercontent.com", "objects.githubusercontent.com"}
                or target.fragment or not re.fullmatch(r"/github-production-release-asset(?:-2e65be)?/[0-9]+/[a-fA-F0-9-]+", target.path)):
            raise ValueError("Unapproved redirect from the published APK")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


class GitHubReleases:
    def __init__(self, work, tools, trust, policy, ledger, draft_id=None):
        self.work, self.tools, self.trust, self.policy = work, tools, trust, policy
        self.draft_id = draft_id
        repo = read_json(gh("api", "repos/" + REPO))
        if repo["private"]:
            raise ValueError("Research Releases require the approved public repository")
        if not read_json(gh("api", f"repos/{REPO}/branches/main"))["protected"]:
            raise ValueError("Protect main before enabling release or renewal")
        remote = self.list()
        expected_tags = {release_tag(row["channel"], row["version"]) for row in ledger.values()}
        research_tags = {r["tag_name"] for r in remote if r["tag_name"].startswith(("research-test-v", "research-stable-v"))}
        for prefix in ("research-test-v", "research-stable-v"):
            pages = read_json(gh("api", "--paginate", "--slurp", f"repos/{REPO}/git/matching-refs/tags/{prefix}?per_page=100"))
            research_tags.update(row["ref"].removeprefix("refs/tags/") for page in pages for row in page)
        if research_tags - expected_tags:
            raise ValueError("An existing Research release or tag is missing from the version ledger")

    def list(self):
        pages = read_json(gh("api", "--paginate", "--slurp", f"repos/{REPO}/releases?per_page=100"))
        return [release for page in pages for release in page]

    def find(self, tag):
        matches = [release for release in self.list() if release["tag_name"] == tag]
        if len(matches) > 1:
            raise ValueError("Duplicate GitHub release")
        return matches[0] if matches else None

    def get(self, release_id):
        return read_json(gh("api", f"repos/{REPO}/releases/{release_id}"))

    def locate(self, entry):
        if self.draft_id is not None:
            release = self.get(self.draft_id)
            self.check_release(entry, release)
            if release["id"] != self.draft_id or release["body"] != entry["notes"]:
                raise ValueError("Release ID or notes do not match the reservation")
            return release
        return self.find(release_tag(entry["channel"], entry["version"]))

    def check_release(self, entry, release):
        tag = release_tag(entry["channel"], entry["version"])
        if (not isinstance(release, dict) or release.get("tag_name") != tag
                or type(release.get("id")) is not int or release["id"] <= 0):
            raise ValueError("Expected a GitHub release for the reserved tag")
        if release.get("prerelease") is not (entry["channel"] == "test"):
            raise ValueError("GitHub release is in the wrong channel")
        self.check_tag(entry, tag)

    def check_tag(self, entry, tag):
        tag_response = read_json(gh("api", f"repos/{REPO}/git/ref/tags/{tag}"))
        if tag_response["object"]["type"] != "commit" or tag_response["object"]["sha"] != entry["commit"]:
            raise ValueError("Release tag does not match the reserved source commit")

    def check_digest(self, entry, file):
        actual = apk_checks(file, entry["version"], entry["code"], self.trust, self.tools, self.policy)
        if any(actual[k] != entry[k] for k in ("size", "sha256", "signer", "minSdk")):
            raise ValueError("Downloaded APK differs from the reserved signed artifact")

    def ensure_draft_and_asset(self, entry, apk):
        tag = release_tag(entry["channel"], entry["version"])
        release = self.locate(entry)
        if release is None:
            refs = read_json(gh("api", f"repos/{REPO}/git/matching-refs/tags/{tag}"))
            if not any(item["ref"] == "refs/tags/" + tag for item in refs):
                gh("api", "--method", "POST", f"repos/{REPO}/git/refs",
                   body={"ref": "refs/tags/" + tag, "sha": entry["commit"]})
            # Never change an existing ref. When recovering from a failed create, verify it first.
            self.check_tag(entry, tag)
            release = read_json(gh("api", "--method", "POST", f"repos/{REPO}/releases", body={
                "tag_name": tag, "name": f"ARETE Research {entry['version']} ({entry['channel']})",
                "draft": True, "prerelease": entry["channel"] == "test", "body": entry["notes"],
            }))
            if not isinstance(release, dict) or release.get("draft") is not True:
                raise ValueError("GitHub did not return the newly created draft")
        self.check_release(entry, release)
        if not release["draft"]:
            self.verify_public(entry, release["id"])
            return release["id"]
        if not release["assets"]:
            self.check_digest(entry, apk)
            self.upload_asset(release["id"], apk, entry)
            release = self.get(release["id"])
            self.check_release(entry, release)
        self.verify_draft(entry, release)
        return release["id"]

    def upload_asset(self, release_id, apk, entry):
        # Use the known release ID and a fixed upload host. Never follow redirects with credentials.
        connection = HTTPSConnection("uploads.github.com", timeout=120)
        query = urlencode({"name": asset_name(entry["version"])})
        try:
            with apk.open("rb") as stream:
                connection.request("POST", f"/repos/{REPO}/releases/{release_id}/assets?{query}", stream, {
                    "Authorization": "Bearer " + os.environ["GH_TOKEN"],
                    "Content-Type": "application/vnd.android.package-archive",
                    "Content-Length": str(entry["size"]),
                    "User-Agent": "ARETE Research Release",
                })
                with connection.getresponse() as response:
                    if response.status != 201:
                        raise RuntimeError(f"GitHub APK upload failed (HTTP {response.status})")
        except HTTPException:
            raise RuntimeError("GitHub APK upload did not return a valid HTTP response") from None
        finally:
            connection.close()

    def verify_draft(self, entry, release):
        name = asset_name(entry["version"])
        assets = release["assets"]
        if len(assets) != 1 or assets[0]["name"] != name or assets[0]["size"] != entry["size"]:
            raise ValueError("Draft asset does not match the reservation. Existing files were kept.")
        with tempfile.TemporaryDirectory(dir=self.work) as folder:
            file = Path(folder) / name
            with file.open("wb") as stream:
                gh("api", f"repos/{REPO}/releases/assets/{assets[0]['id']}",
                   "-H", "Accept: application/octet-stream", output=stream)
            self.check_digest(entry, file)

    def publish_and_verify(self, entry, release_id):
        release = self.get(release_id)
        self.check_release(entry, release)
        if release["draft"]:
            self.verify_draft(entry, release)
            gh("api", "--method", "PATCH", f"repos/{REPO}/releases/{release['id']}",
               body={"draft": False, "make_latest": "false"})
        verified = self.verify_public(entry, release_id)
        if not verified.get("immutable", False):
            print("::warning::GitHub did not report an immutable release. The signed digest and version ledger remain enforced.")
        return verified["published_at"]

    def verify_public(self, entry, release_id=None):
        release = self.get(release_id) if release_id is not None else self.locate(entry)
        if release is None or release["draft"] or not release["published_at"]:
            raise ValueError("Expected a published Research release")
        self.check_release(entry, release)
        name = asset_name(entry["version"])
        url = asset_url(entry["channel"], entry["version"])
        assets = release["assets"]
        if (len(assets) != 1 or assets[0]["name"] != name or assets[0]["browser_download_url"] != url
                or assets[0]["size"] != entry["size"]):
            raise ValueError("Published asset does not match the reservation")
        with tempfile.TemporaryDirectory(dir=self.work) as folder:
            file = Path(folder) / name
            for attempt in range(3):
                try:
                    with build_opener(GitHubAssetRedirect()).open(url, timeout=30) as stream, file.open("wb") as target:
                        remaining = min(entry["size"], MAX_APK)
                        while chunk := stream.read(1024 * 1024):
                            remaining -= len(chunk)
                            if remaining < 0:
                                raise ValueError("Published APK exceeds the signed size")
                            target.write(chunk)
                    break
                except OSError:
                    if attempt == 2:
                        raise ValueError("Published APK was not publicly downloadable") from None
                    time.sleep(3)
            self.check_digest(entry, file)
        return release


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("release", "check-recovery", "resume", "renew"))
    parser.add_argument("--channel", choices=CHANNELS)
    parser.add_argument("--version")
    parser.add_argument("--code", type=int)
    parser.add_argument("--commit")
    parser.add_argument("--notes")
    parser.add_argument("--unsigned", type=Path)
    parser.add_argument("--trust", type=Path, required=True)
    parser.add_argument("--policy", type=Path, required=True)
    parser.add_argument("--tools", type=Path, required=True)
    parser.add_argument("--inventory", type=Path)
    parser.add_argument("--draft-id", type=int)
    args = parser.parse_args()
    renewal = args.mode == "renew"
    recovery = args.mode in {"check-recovery", "resume"}
    activation = "RESEARCH_RENEWAL_LIVE" if renewal else "RESEARCH_RELEASE_LIVE"
    if (os.getenv(activation) != "true" or os.getenv("GITHUB_REPOSITORY") != REPO or os.getenv("GITHUB_REF") != "refs/heads/main"
            or os.getenv("GITHUB_EVENT_NAME") not in ({"schedule", "workflow_dispatch"} if renewal else {"workflow_dispatch"})):
        raise ValueError("Live Research workflow is disabled or not running from protected main")
    if renewal and any(name.startswith("RESEARCH_APK_STORE_") for name in os.environ):
        raise ValueError("Renewal environment must not receive the APK signing key")
    if recovery and (args.draft_id is None or args.draft_id <= 0):
        raise ValueError("Recovery requires an explicit positive GitHub draft release ID")
    if not recovery and args.draft_id is not None:
        raise ValueError("A draft ID is only supported during recovery")
    _, _, public = load_trust(args.trust)
    with tempfile.TemporaryDirectory(prefix="arete-release-") as directory:
        work = Path(directory)
        log = IndexRepository(work / "index")
        releases = GitHubReleases(work, args.tools, args.trust, args.policy, log.ledger, args.draft_id)
        now = datetime.now(timezone.utc).replace(microsecond=0)
        if renewal:
            renew_due(log, releases, public, now)
            return
        validate_request(args.channel, args.version, args.code, args.commit)
        if (not recovery and args.commit != os.environ["GITHUB_SHA"]) or os.environ["GITHUB_ACTOR"].casefold() != "chartedkey":
            raise ValueError("Release requires dispatch by the owner from the selected main commit")
        if not args.notes or len(args.notes.encode("utf-16-le")) // 2 > 4000 or any(
                (ord(ch) < 32 or 127 <= ord(ch) <= 159) and ch not in "\n\t" for ch in args.notes):
            raise ValueError("Release notes are empty or malformed")
        reject_secret(args.notes.encode("utf-8"), known_secrets())
        request = dict(channel=args.channel, version=args.version, code=args.code, commit=args.commit, notes=args.notes)
        if recovery:
            if str(args.code) not in log.ledger:
                raise ValueError("Recovery requires an existing versionCode reservation")
            reserved = plan_release(log.ledger, request)
            if reserved["state"] != "reserved":
                raise ValueError("Recovery requires an unfinished versionCode reservation")
            releases.locate(reserved)
        audit_dependencies(args.inventory, args.policy)
        # Verify the separately stored index signer before reserving or publishing any APK.
        sign_index({"probe": "ARETE Research release signer"}, public)
        apk = work / asset_name(args.version)
        receipt = sign_apk(args.unsigned, apk, args.tools, args.policy, args.trust, args.version, args.code)
        if recovery:
            check_recovery_artifact(reserved, receipt)
            print(f"Rebuilt signed APK matches reserved SHA-256 {reserved['sha256']}")
            if args.mode == "check-recovery":
                return
        deliver(log, releases, {**request, **receipt}, apk, public, now)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, RuntimeError, subprocess.SubprocessError, OSError, KeyError) as failure:
        if isinstance(failure, subprocess.SubprocessError):
            raise SystemExit("Research release cryptographic or build-tool verification failed.") from None
        raise SystemExit(f"Research release stopped: {failure}") from None
