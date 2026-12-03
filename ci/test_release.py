# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
import urllib.request
from unittest.mock import patch

import publish_github_release as release


STATE = {"source_sha": "b" * 40, "pipeline_id": "10", "pipeline_iid": 5}


class FakeGitHub:
    def __init__(self, apk, digest, existing=None):
        self.apk = apk
        self.digest = digest
        self.existing = existing
        self.writes = []
        self.corrupt_download = False

    def request(self, method, path, data=None, **kwargs):
        if method == "GET":
            if path == "":
                return {"full_name": release.REPO, "archived": False, "disabled": False}
            if path == f"git/ref/tags/{release.TAG}":
                return {"ref": f"refs/tags/{release.TAG}"}
            if path == f"releases/tags/{release.TAG}":
                return self.existing
            raise AssertionError(path)
        self.writes.append((method, path, data))
        if path == "releases":
            return {"id": 123}
        if path.startswith("releases/123/assets?"):
            return {"id": 456, "state": "uploaded", "size": self.apk.stat().st_size}
        if path == "releases/123" and method == "PATCH":
            return data
        raise AssertionError((method, path))

    def assets(self, release_id):
        return []

    def download_digest(self, asset_id):
        return self.apk.stat().st_size, "0" * 64 if self.corrupt_download else self.digest


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        printer = patch("builtins.print")
        printer.start()
        self.addCleanup(printer.stop)
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        output = self.root / release.OUTPUT
        output.mkdir(parents=True)
        self.apk = output / "WearTAK-Plugin-Aster-5.9.0-p5.apk"
        self.apk.write_bytes(b"synthetic publisher fixture, not an APK")
        self.digest = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        self.apk.with_name(self.apk.name + ".sha256").write_text(
            f"{self.digest}  {self.apk.name}\n",
        )
        self.apk.with_name(self.apk.name + ".provenance.txt").write_text(
            f"source_sha={STATE['source_sha']}\npipeline_id=10\npipeline_iid=5\njob_id=20\n"
            "package=com.weartak.plugin.aster\nversion_name=5.9.0-p5+bbbbbbbb\nversion_code=5\n"
            f"signer_sha256={release.SIGNER}\nchannel=evaluation\n",
        )

    def test_only_canonical_protected_main_can_publish(self):
        env = {
            "CI_SERVER_HOST": "git.tak.gov",
            "CI_PROJECT_PATH": "weartak-plugins/weartak-plugin-aster",
            "CI_PROJECT_ID": "6988",
            "CI_DEFAULT_BRANCH": "main",
            "CI_COMMIT_BRANCH": "main",
            "CI_COMMIT_REF_PROTECTED": "true",
            "CI_PIPELINE_SOURCE": "push",
            "CI_PIPELINE_ID": "10",
            "CI_PIPELINE_IID": "5",
            "CI_COMMIT_SHA": STATE["source_sha"],
            "CI_COMMIT_SHORT_SHA": "bbbbbbbb",
            "ASTER_GITHUB_TOKEN": "synthetic-not-a-credential",
        }
        self.assertEqual(STATE, release.configuration(env))
        for key, invalid in (
            ("CI_SERVER_HOST", "github.com"),
            ("CI_PROJECT_PATH", "fork/aster"),
            ("CI_COMMIT_REF_PROTECTED", "false"),
            ("CI_PIPELINE_SOURCE", "merge_request_event"),
            ("CI_PIPELINE_IID", ""),
            ("CI_PIPELINE_IID", "0"),
            ("CI_PIPELINE_IID", "05"),
            ("CI_COMMIT_SHA", ""),
            ("CI_COMMIT_SHA", "b" * 39),
            ("CI_COMMIT_SHA", "B" * 40),
            ("CI_COMMIT_SHORT_SHA", "cccccccc"),
            ("CI_COMMIT_SHORT_SHA", ""),
            ("ASTER_GITHUB_TOKEN", ""),
        ):
            with self.subTest(key=key), self.assertRaises(release.PublishError):
                release.configuration(dict(env, **{key: invalid}))
        for key in ("CI_PIPELINE_IID", "CI_COMMIT_SHA"):
            with self.subTest(missing=key), self.assertRaises(release.PublishError):
                release.configuration({name: value for name, value in env.items() if name != key})
        self.assertEqual(STATE, release.configuration({
            name: value for name, value in env.items() if name != "CI_COMMIT_SHORT_SHA"
        }))

    def test_modified_binary_or_wrong_source_is_rejected(self):
        self.assertEqual((self.apk, self.digest), release.artifact(self.root, STATE))
        with self.assertRaises(release.PublishError):
            release.artifact(self.root, dict(STATE, source_sha="c" * 40))
        self.apk.write_bytes(b"modified binary")
        with self.assertRaises(release.PublishError):
            release.artifact(self.root, STATE)

    def test_qualification_channel_is_never_accepted_by_publisher(self):
        provenance = self.apk.with_name(self.apk.name + ".provenance.txt")
        provenance.write_text(provenance.read_text().replace("channel=evaluation", "channel=qualification"))
        with self.assertRaises(release.PublishError):
            release.artifact(self.root, STATE)

    def test_previous_version_provenance_is_rejected(self):
        provenance = self.apk.with_name(self.apk.name + ".provenance.txt")
        original = provenance.read_text()
        for version in ("5.9.0", "5.9.0-p4+bbbbbbbb", "5.9.0-p5+cccccccc"):
            with self.subTest(version=version):
                provenance.write_text(original.replace("5.9.0-p5+bbbbbbbb", version))
                with self.assertRaises(release.PublishError):
                    release.artifact(self.root, STATE)

    def test_auth_preflight_does_not_read_artifacts_or_publish(self):
        api = FakeGitHub(self.apk, self.digest)
        with (
            patch.object(release, "configuration", return_value=STATE),
            patch.object(release, "GitHub", return_value=api),
            patch.object(release, "artifact", side_effect=AssertionError("Artifact read in auth check")),
            patch.dict(os.environ, {"ASTER_GITHUB_TOKEN": "synthetic-not-a-credential"}),
            patch("sys.argv", ["publish_github_release.py", "--check-auth"]),
        ):
            self.assertEqual(0, release.main())
        self.assertEqual([], api.writes)

    def test_repository_preflight_uses_canonical_root_endpoint(self):
        api = release.GitHub("synthetic-not-a-credential")
        with patch.object(api.opener, "open") as opened:
            opened.return_value = io.BytesIO(json.dumps({
                "full_name": release.REPO, "archived": False, "disabled": False,
            }).encode())
            release.verify_repository(api)
        request = opened.call_args.args[0]
        self.assertEqual("GET", request.get_method())
        self.assertEqual(
            "https://api.github.com/repos/aegorsuch/weartak-plugin-aster",
            request.full_url,
        )

    def test_publication_stays_draft_until_download_verified_and_is_stable(self):
        api = FakeGitHub(self.apk, self.digest)
        release.publish(api, STATE, self.apk, self.digest)
        self.assertEqual(("POST", "releases"), api.writes[0][:2])
        self.assertTrue(api.writes[0][2]["draft"])
        self.assertFalse(api.writes[0][2]["prerelease"])
        final = api.writes[-1]
        self.assertEqual(("PATCH", "releases/123"), final[:2])
        self.assertFalse(final[2]["draft"])
        self.assertFalse(final[2]["prerelease"])
        self.assertNotIn("make_latest", final[2])
        self.assertEqual("TAK.gov Aster evaluation (5.9.0-p5)", final[2]["name"])
        self.assertIn("Not a working WearTAK transport", final[2]["body"])

    def test_owned_stable_release_is_updated_without_changing_latest_policy(self):
        api = FakeGitHub(self.apk, self.digest, self.existing(
            pipeline_iid=4, source_sha="a" * 40, sha256="1" * 64,
        ))
        release.publish(api, STATE, self.apk, self.digest)
        final = api.writes[-1]
        self.assertEqual(("PATCH", "releases/123"), final[:2])
        self.assertFalse(final[2]["prerelease"])
        self.assertNotIn("make_latest", final[2])
        self.assertIn(f'"pipeline_iid": {STATE["pipeline_iid"]}', final[2]["body"])
        self.assertIn(self.digest, final[2]["body"])

    def test_corrupt_remote_download_does_not_publish_or_delete_any_assets(self):
        api = FakeGitHub(self.apk, self.digest)
        api.corrupt_download = True
        with self.assertRaises(release.PublishError):
            release.publish(api, STATE, self.apk, self.digest)
        self.assertFalse(any(method in ("PATCH", "DELETE") for method, _, _ in api.writes))

    def test_unmanaged_or_prerelease_is_never_overwritten(self):
        owned = self.existing()
        for existing in (
            {"tag_name": release.TAG, "prerelease": False, "body": "user-authored release"},
            self.existing(prerelease=True),
            {**owned, "tag_name": "another-tag"},
            {"id": 123, "tag_name": release.TAG, "body": owned["body"]},
            {**owned, "body": owned["body"] + owned["body"]},
        ):
            api = FakeGitHub(self.apk, self.digest, existing)
            with self.assertRaises(release.PublishError):
                release.publish(api, STATE, self.apk, self.digest)
            self.assertEqual([], api.writes)

    def test_older_pipeline_and_same_pipeline_substitution_never_write(self):
        api = FakeGitHub(self.apk, self.digest, self.existing(pipeline_iid=6))
        release.publish(api, STATE, self.apk, self.digest)
        self.assertEqual([], api.writes)
        api = FakeGitHub(self.apk, self.digest, self.existing(sha256="0" * 64))
        with self.assertRaises(release.PublishError):
            release.publish(api, STATE, self.apk, self.digest)
        self.assertEqual([], api.writes)

    def test_redirect_never_forwards_credential_or_downgrades_https(self):
        request = urllib.request.Request(
            "https://api.github.com/asset", headers={"Authorization": "Bearer synthetic"},
        )
        handler = release.SafeRedirect()
        redirected = handler.redirect_request(
            request, None, 302, "Found", {}, "https://storage.example/asset",
        )
        self.assertIsNone(redirected.get_header("Authorization"))
        with self.assertRaises(release.PublishError):
            handler.redirect_request(request, None, 302, "Found", {}, "http://storage.example/asset")

    def existing(self, prerelease=False, **changes):
        state = {**STATE, "sha256": self.digest, **changes}
        return {
            "id": 123, "tag_name": release.TAG, "prerelease": prerelease,
            "body": f"<!-- {release.MARKER} {json.dumps(state)} -->",
        }


if __name__ == "__main__":
    unittest.main()
