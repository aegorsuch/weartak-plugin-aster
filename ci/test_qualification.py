# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import package_qualification as qualification


ENV = {
    "CI_SERVER_HOST": "git.tak.gov",
    "CI_PROJECT_PATH": "weartak-plugins/weartak-plugin-aster",
    "CI_PROJECT_ID": "6988",
    "CI_COMMIT_BRANCH": "main",
    "CI_DEFAULT_BRANCH": "main",
    "CI_COMMIT_REF_PROTECTED": "true",
    "CI_PIPELINE_SOURCE": "api",
    "ASTER_SIGNED_QUALIFICATION": "true",
    "CI_COMMIT_SHA": "b" * 40,
    "CI_PIPELINE_ID": "10",
    "CI_PIPELINE_IID": "5",
    "CI_JOB_ID": "20",
    "WEARTAK_RELEASE_KEYSTORE_FILE": "synthetic-keystore-not-a-credential",
    "RELEASE_KEY_ALIAS": "synthetic-alias",
    "RELEASE_STORE_PASSWORD": "synthetic-not-a-credential",
    "RELEASE_KEY_PASSWORD": "synthetic-not-a-credential",
}


class QualificationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.library = b"synthetic library fixture, not executable"
        self.native_hash = hashlib.sha256(self.library).hexdigest()
        self.apk = self.root / "fixture.apk"
        self.write_apk(self.apk)
        self.certificates = f"Signer #1 certificate SHA-256 digest: {qualification.SIGNER}\n"
        self.identity = ("com.weartak.plugin.aster", "5", "0.1.0-evaluation")
        self.badging = "package: name='%s' versionCode='%s' versionName='%s'\n" % self.identity

    def write_apk(self, path, native=True, abi="x86_64"):
        with zipfile.ZipFile(path, "w") as archive:
            if native:
                archive.writestr(f"lib/{abi}/libweartak_aster_spike.so", self.library)
            archive.writestr("assets/legal/LICENSE", "synthetic legal fixture")
            archive.writestr("assets/legal/native-dependencies/inventory.json", "{}")

    def test_only_explicit_protected_canonical_web_or_api_signs(self):
        for source in ("web", "api"):
            state = qualification.configuration(dict(ENV, CI_PIPELINE_SOURCE=source))
            self.assertEqual("b" * 40, state["source_sha"])
        for key, value in (
            ("CI_SERVER_HOST", "example.invalid"), ("CI_PROJECT_ID", "999"),
            ("CI_COMMIT_BRANCH", "feature"), ("CI_DEFAULT_BRANCH", "feature"),
            ("CI_COMMIT_REF_PROTECTED", "false"), ("ASTER_SIGNED_QUALIFICATION", "false"),
            ("CI_PIPELINE_SOURCE", "push"), ("CI_PIPELINE_SOURCE", "merge_request_event"),
            ("CI_COMMIT_SHA", ""), ("CI_JOB_ID", "0"),
        ):
            with self.subTest(key=key, value=value), self.assertRaises(qualification.QualificationError):
                qualification.configuration(dict(ENV, **{key: value}))

    def test_wrong_or_additional_signer_never_qualifies(self):
        for certificates in (
            "Signer #1 certificate SHA-256 digest: " + "0" * 64,
            self.certificates + "Signer #2 certificate SHA-256 digest: " + qualification.SIGNER,
        ):
            with patch.object(qualification, "run", return_value=certificates):
                with self.assertRaises(qualification.QualificationError):
                    qualification.verify_apk(self.apk, Path("tools"), self.identity, self.native_hash)

    def test_package_native_payload_and_emulator_abi_must_match(self):
        with patch.object(qualification, "run", side_effect=[self.certificates, self.badging]):
            qualification.verify_apk(self.apk, Path("tools"), self.identity, self.native_hash)
        for identity, native_hash in (
            (("wrong.package", "5", "0.1.0-evaluation"), self.native_hash),
            (self.identity, "0" * 64),
            (self.identity, None),
        ):
            with patch.object(qualification, "run", side_effect=[self.certificates, self.badging]):
                with self.assertRaises(qualification.QualificationError):
                    qualification.verify_apk(self.apk, Path("tools"), identity, native_hash)
        self.write_apk(self.apk, abi="arm64-v8a")
        with patch.object(qualification, "run", side_effect=[self.certificates, self.badging]):
            with self.assertRaises(qualification.QualificationError):
                qualification.verify_apk(self.apk, Path("tools"), self.identity, self.native_hash)

    def test_metadata_uses_aapt2_for_package_identity(self):
        with patch.object(qualification, "run", return_value=self.badging) as tool:
            qualification.verify_payload(self.apk, Path("tools"), self.identity, self.native_hash)
        command = tool.call_args.args[0]
        self.assertEqual(["dump", "badging", str(self.apk)], command[1:])
        self.assertTrue(command[0].endswith("aapt2"))

    def prepare_inputs(self):
        directory = self.root / "build/emulator-apks"
        directory.mkdir(parents=True)
        names = ("WearTAK-Plugin-Aster-0.1.0-evaluation-p5.apk", "aster-pilot-peer.apk", "aster-sdk-host-probe.apk")
        records = []
        for name in names:
            path = directory / name
            self.write_apk(path, native=name != "aster-sdk-host-probe.apk")
            records.append(f"{qualification.digest(path)}  build/emulator-apks/{name}\n")
        (self.root / "build/emulator-apks.sha256").write_text("".join(records))
        (self.root / "build/native-inputs.sha256").write_text(
            f"{self.native_hash}  build/emulator-jni/x86_64/libweartak_aster_spike.so\n",
        )
        return directory

    def test_modified_input_fails_before_any_signing(self):
        directory = self.prepare_inputs()
        (directory / "aster-sdk-host-probe.apk").write_bytes(b"substitution")
        with patch.object(qualification, "run") as tools:
            with self.assertRaises(qualification.QualificationError):
                qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
            tools.assert_not_called()

    def test_wrong_input_package_fails_before_signing(self):
        self.prepare_inputs()
        with patch.object(qualification, "run", side_effect=[
            "", "package: name='wrong.package' versionCode='5' versionName='0.1.0-evaluation'\n",
        ]) as tools:
            with self.assertRaises(qualification.QualificationError):
                qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
        self.assertTrue(all(call.args[0][1] != "sign" for call in tools.call_args_list))

    def test_fixture_packaging_preserves_hashes_and_marks_nonpublishing(self):
        self.prepare_inputs()

        def fake_tool(command):
            if command[1] == "sign":
                shutil.copyfile(command[-1], command[command.index("--out") + 1])
                self.assertIn("env:RELEASE_STORE_PASSWORD", command)
                self.assertNotIn(ENV["RELEASE_STORE_PASSWORD"], command)
                return ""
            if command[1] == "verify":
                return self.certificates
            name = Path(command[-1]).name
            identity = (
                ("com.weartak.aster.eval", "1", "0.1-evaluation") if name.startswith("aster-pilot-peer")
                else ("com.weartak.plugin.aster.hosttest", "1", "0.1.0-test") if name.startswith("aster-sdk-host")
                else self.identity
            )
            return "package: name='%s' versionCode='%s' versionName='%s'\n" % identity

        with patch.object(qualification, "run", side_effect=fake_tool), patch("builtins.print"):
            qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
        outputs = list((self.root / qualification.OUTPUT).glob("*.apk"))
        self.assertEqual(3, len(outputs))
        for apk in outputs:
            record = json.loads(apk.with_name(apk.name + ".provenance.json").read_text())
            self.assertEqual(qualification.digest(apk), record["sha256"])
            self.assertEqual("qualification", record["channel"])
            self.assertFalse(record["publication"])
            self.assertFalse(record["operational"])
            self.assertFalse(record["watch_installation"])


if __name__ == "__main__":
    unittest.main()
