import json
from pathlib import Path
import unittest
from unittest.mock import Mock, patch

from release_github import GitHubReleases, main
from test_release_pipeline import entry


def encoded(value):
    return json.dumps(value).encode()


class GitHubReleaseTest(unittest.TestCase):
    def setUp(self):
        self.record = entry()
        self.apk = Path("ARETE-Research-0.1.0.apk")
        self.tag = "research-test-v0.1.0"
        self.draft = dict(id=480963097, tag_name=self.tag, draft=True, prerelease=True, assets=[],
                          body=self.record["notes"])
        self.with_asset = {**self.draft, "assets": [{"id": 99, "name": self.apk.name, "size": self.record["size"]}]}
        self.git_tag = {"object": {"type": "commit", "sha": self.record["commit"]}}
        self.upload = Mock()
        self.api = self.enterContext(patch("release_github.gh", side_effect=self.respond))

    def respond(self, _, *args, body=None):
        endpoint = args[-1]
        if endpoint == "repos/Chartedkey/ARETE":
            return encoded({"private": False})
        if endpoint.endswith("/branches/main"):
            return encoded({"protected": True})
        if "/matching-refs/" in endpoint or endpoint.endswith("/releases?per_page=100"):
            return encoded([[]] if "--slurp" in args else [])
        if endpoint.endswith("/git/refs") and body == {"ref": f"refs/tags/{self.tag}", "sha": self.record["commit"]}:
            return encoded(self.git_tag)
        if endpoint.endswith(f"/git/ref/tags/{self.tag}"):
            return encoded(self.git_tag)
        if endpoint.endswith("/releases") and args[:2] == ("--method", "POST"):
            return encoded(self.draft)
        if endpoint.endswith(f"/releases/{self.draft['id']}"):
            if body is not None and (args[:2] != ("--method", "PATCH") or body != {"draft": False, "make_latest": "false"}):
                raise AssertionError(f"Unexpected release update {args}")
            return encoded(self.with_asset if self.upload.called else self.draft)
        raise AssertionError(f"Unexpected API operation {args}")

    def client(self, draft_id=None):
        client = GitHubReleases(Path("."), None, None, None, {"1": self.record}, draft_id)
        self.upload = self.enterContext(patch.object(client, "upload_asset"))
        self.verify = self.enterContext(patch.object(client, "verify_draft"))
        self.digest = self.enterContext(patch.object(client, "check_digest"))
        return client

    def test_create_response_is_used_when_list_has_not_refreshed(self):
        client = self.client()
        self.assertEqual(client.ensure_draft_and_asset(self.record, self.apk), self.draft["id"])
        self.digest.assert_called_once_with(self.record, self.apk)
        self.upload.assert_called_once_with(self.draft["id"], self.apk, self.record)
        self.verify.assert_called_once_with(self.record, self.with_asset)
        self.assertEqual(sum(call.args[-1].endswith("/releases?per_page=100") for call in self.api.call_args_list), 2)

    def test_existing_draft_recovers_by_id_and_preserves_a_previous_upload(self):
        client = self.client(self.draft["id"])
        self.api.reset_mock()
        for _ in range(2):
            self.assertEqual(client.ensure_draft_and_asset(self.record, self.apk), self.draft["id"])
        self.upload.assert_called_once()
        self.assertFalse(any("POST" in call.args for call in self.api.call_args_list))

    def test_publication_verifies_and_patches_the_same_id(self):
        client = self.client(self.draft["id"])
        release_id = client.ensure_draft_and_asset(self.record, self.apk)
        self.api.reset_mock()
        with patch.object(client, "verify_public", return_value={"immutable": True, "published_at": "release date"}) as verify:
            self.assertEqual(client.publish_and_verify(self.record, release_id), "release date")
        verify.assert_called_once_with(self.record, release_id)
        self.api.assert_any_call("api", "--method", "PATCH", f"repos/Chartedkey/ARETE/releases/{release_id}",
                                 body={"draft": False, "make_latest": "false"})
        self.assertFalse(any(call.args[-1].endswith("/releases?per_page=100") for call in self.api.call_args_list))

    def test_recovery_rejects_repointed_tag_before_upload(self):
        client = self.client(self.draft["id"])
        self.git_tag["object"]["sha"] = "c" * 40
        with self.assertRaisesRegex(ValueError, "reserved source commit"):
            client.ensure_draft_and_asset(self.record, self.apk)
        self.upload.assert_not_called()

    def test_check_recovery_validates_signed_bytes_without_publishing(self):
        reservation = {**self.record, "state": "reserved"}
        receipt = {key: reservation[key] for key in ("size", "sha256", "signer", "minSdk")}
        environment = dict(RESEARCH_RELEASE_LIVE="true", GITHUB_REPOSITORY="Chartedkey/ARETE",
                           GITHUB_REF="refs/heads/main", GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_ACTOR="Chartedkey")
        args = ["release_github.py", "check-recovery", "--channel", "test", "--version", "0.1.0", "--code", "1",
                "--commit", reservation["commit"], "--notes", reservation["notes"], "--draft-id", str(self.draft["id"]),
                "--trust", "trust.json", "--policy", "policy.json", "--tools", "."]
        with (patch.dict("os.environ", environment, clear=True), patch("sys.argv", args),
              patch("release_github.IndexRepository") as index, patch("release_github.load_trust", return_value=(None, None, b"key")),
              patch("release_github.audit_dependencies"), patch("release_github.sign_index"),
              patch("release_github.sign_apk", return_value=receipt) as sign, patch("release_github.deliver") as deliver):
            index.return_value.ledger = {"1": reservation}
            with patch("builtins.print"):
                main()
            sign.assert_called_once()
            sign.return_value = {**receipt, "sha256": "d" * 64}
            with self.assertRaisesRegex(ValueError, "differs from the reserved signed artifact"):
                main()
            deliver.assert_not_called()
            index.return_value.save.assert_not_called()
            self.assertFalse(any("POST" in call.args or "PATCH" in call.args for call in self.api.call_args_list))


if __name__ == "__main__":
    unittest.main()
