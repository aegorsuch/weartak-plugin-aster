# SPDX-License-Identifier: GPL-3.0-or-later
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("sync_github.sh")
SHA = "a" * 40
FAKE_GIT = """#!/bin/sh
[ -z "${GIT_SSL_NO_VERIFY:-}" ] || exit 3
[ -z "${GIT_CONFIG_COUNT:-}" ] || exit 3
printf '%s\\n' "$*" >> "$FAKE_LOG"
case "$*" in
  "rev-parse HEAD") printf '%s\\n' "$FAKE_HEAD" ;;
  *" push --no-follow-tags "*) exit "${FAKE_PUSH_EXIT:-0}" ;;
  *" ls-remote --refs https://git.tak.gov/"*)
    [ "${FAKE_CANONICAL_EXIT:-0}" = 0 ] || exit 1
    printf '%s\\trefs/heads/main\\n' "$FAKE_CANONICAL" ;;
  *" ls-remote --refs https://github.com/"*)
    printf '%s\\trefs/heads/main\\n' "$FAKE_REMOTE" ;;
  *) exit 2 ;;
esac
"""


def shell_path(path):
    value = str(path)
    if os.name == "nt":
        return "/" + value[0].lower() + value[2:].replace("\\", "/")
    return value


class SourceSyncTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        root = Path(self.directory.name)
        git = root / "git"
        git.write_text(FAKE_GIT, encoding="utf-8")
        git.chmod(0o755)
        self.log = root / "git.log"
        self.env = {
            **os.environ,
            "TEST_BIN": shell_path(root),
            "CI_SERVER_HOST": "git.tak.gov",
            "CI_PROJECT_ID": "6988",
            "CI_PROJECT_PATH": "weartak-plugins/weartak-plugin-aster",
            "CI_DEFAULT_BRANCH": "main",
            "CI_COMMIT_BRANCH": "main",
            "CI_COMMIT_TAG": "",
            "CI_COMMIT_REF_PROTECTED": "true",
            "CI_PIPELINE_SOURCE": "push",
            "CI_COMMIT_SHA": SHA,
            "ASTER_GITHUB_SYNC_ENABLED": "true",
            "ASTER_GITHUB_TOKEN": "synthetic-credential",
            "CI_JOB_TOKEN": "synthetic-job-credential",
            "FAKE_LOG": shell_path(self.log),
            "FAKE_HEAD": SHA,
            "FAKE_CANONICAL": SHA,
            "FAKE_REMOTE": SHA,
        }

    def run_sync(self, **overrides):
        return subprocess.run(
            ["sh", "-c", 'PATH="$TEST_BIN:$PATH"; export PATH; exec sh "$1"', "sh", shell_path(SCRIPT)],
            env={**self.env, **overrides},
            text=True,
            capture_output=True,
            check=False,
        )

    def calls(self):
        return self.log.read_text(encoding="utf-8") if self.log.exists() else ""

    def test_only_main_is_pushed_and_verified_without_credentials_in_arguments(self):
        result = self.run_sync()
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self.calls()
        self.assertIn(
            f"push --no-follow-tags https://github.com/aegorsuch/weartak-plugin-aster.git {SHA}:refs/heads/main",
            calls,
        )
        self.assertIn(
            "ls-remote --refs https://git.tak.gov/weartak-plugins/weartak-plugin-aster.git refs/heads/main",
            calls,
        )
        self.assertIn(
            "ls-remote --refs https://github.com/aegorsuch/weartak-plugin-aster.git refs/heads/main",
            calls,
        )
        self.assertIn("http.followRedirects=false", calls)
        self.assertIn("http.sslVerify=true", calls)
        self.assertLess(calls.index("https://git.tak.gov/"), calls.index(" push "))
        self.assertLess(calls.index(" push "), calls.index("ls-remote --refs https://github.com/"))
        self.assertNotIn("--force", calls)
        self.assertNotIn("synthetic-credential", calls + result.stdout + result.stderr)
        self.assertNotIn("synthetic-job-credential", calls + result.stdout + result.stderr)

    def test_untrusted_or_disabled_context_never_pushes(self):
        for key, value in (
            ("CI_SERVER_HOST", "example.com"),
            ("CI_PROJECT_ID", "1"),
            ("CI_PROJECT_PATH", "fork/aster"),
            ("CI_DEFAULT_BRANCH", "develop"),
            ("CI_COMMIT_BRANCH", "feature"),
            ("CI_COMMIT_TAG", "v1.0.0"),
            ("CI_COMMIT_REF_PROTECTED", "false"),
            ("CI_PIPELINE_SOURCE", "web"),
            ("ASTER_GITHUB_SYNC_ENABLED", "false"),
            ("CI_COMMIT_SHA", "not-a-sha"),
            ("ASTER_GITHUB_TOKEN", ""),
            ("CI_JOB_TOKEN", ""),
            ("FAKE_HEAD", "b" * 40),
            ("FAKE_CANONICAL", "b" * 40),
            ("FAKE_CANONICAL_EXIT", "1"),
        ):
            with self.subTest(key=key):
                result = self.run_sync(**{key: value})
                self.assertNotEqual(0, result.returncode)
                self.assertNotIn(" push ", self.calls())

    def test_rejected_push_or_mismatched_remote_fails(self):
        result = self.run_sync(FAKE_PUSH_EXIT="1")
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("ls-remote --refs https://github.com/", self.calls())
        self.log.unlink()
        result = self.run_sync(FAKE_REMOTE="b" * 40)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Public main did not match", result.stderr)

    def test_inherited_git_overrides_cannot_disable_tls_or_rewrite_config(self):
        result = self.run_sync(GIT_SSL_NO_VERIFY="1", GIT_CONFIG_COUNT="1")
        self.assertEqual(0, result.returncode, result.stderr)


if __name__ == "__main__":
    unittest.main()
