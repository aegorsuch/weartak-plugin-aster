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
    "CI_COMMIT_SHORT_SHA": "bbbbbbbb",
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
        self.armv7_library = b"synthetic ARMv7 library fixture, not executable"
        self.armv7_hash = hashlib.sha256(self.armv7_library).hexdigest()
        self.apk = self.root / "fixture.apk"
        self.write_apk(self.apk)
        self.certificates = f"Signer #1 certificate SHA-256 digest: {qualification.SIGNER}\n"
        self.identity = ("com.weartak.plugin.aster", "5", "5.9.0-p5+bbbbbbbb")
        self.badging = "package: name='%s' versionCode='%s' versionName='%s'\n" % self.identity

    def write_apk(self, path, native=True, abi="x86_64", library=None):
        with zipfile.ZipFile(path, "w") as archive:
            if native:
                archive.writestr(f"lib/{abi}/libweartak_aster_spike.so", self.library if library is None else library)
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
            ("CI_COMMIT_SHA", ""), ("CI_COMMIT_SHA", "b" * 39),
            ("CI_COMMIT_SHA", "B" * 40), ("CI_COMMIT_SHORT_SHA", "cccccccc"),
            ("CI_COMMIT_SHORT_SHA", ""), ("CI_PIPELINE_IID", ""),
            ("CI_PIPELINE_IID", "0"), ("CI_PIPELINE_IID", "05"), ("CI_JOB_ID", "0"),
        ):
            with self.subTest(key=key, value=value), self.assertRaises(qualification.QualificationError):
                qualification.configuration(dict(ENV, **{key: value}))
        for key in ("CI_PIPELINE_IID", "CI_COMMIT_SHA"):
            with self.subTest(missing=key), self.assertRaises(qualification.QualificationError):
                qualification.configuration({name: value for name, value in ENV.items() if name != key})
        self.assertEqual(qualification.configuration(ENV), qualification.configuration({
            name: value for name, value in ENV.items() if name != "CI_COMMIT_SHORT_SHA"
        }))

    def test_wrong_or_additional_signer_never_qualifies(self):
        for certificates in (
            "Signer #1 certificate SHA-256 digest: " + "0" * 64,
            self.certificates + "Signer #2 certificate SHA-256 digest: " + qualification.SIGNER,
        ):
            with patch.object(qualification, "run", return_value=certificates):
                with self.assertRaises(qualification.QualificationError):
                    qualification.verify_apk(self.apk, Path("tools"), self.identity, self.native_hash, "x86_64")

    def test_package_native_payload_and_abi_must_match(self):
        with patch.object(qualification, "run", side_effect=[self.certificates, self.badging]):
            qualification.verify_apk(self.apk, Path("tools"), self.identity, self.native_hash, "x86_64")
        for identity, native_hash in (
            (("wrong.package", "5", "5.9.0"), self.native_hash),
            (("com.weartak.plugin.aster", "5", "5.9.0"), self.native_hash),
            (("com.weartak.plugin.aster", "5", "5.9.0-p5+cccccccc"), self.native_hash),
            (("com.weartak.plugin.aster", "5", "5.9.0-p4+bbbbbbbb"), self.native_hash),
            (("com.weartak.plugin.aster", "5", "0.1.0-evaluation"), self.native_hash),
            (self.identity, "0" * 64),
            (self.identity, None),
        ):
            with patch.object(qualification, "run", side_effect=[self.certificates, self.badging]):
                with self.assertRaises(qualification.QualificationError):
                    qualification.verify_apk(self.apk, Path("tools"), identity, native_hash, "x86_64")
        with patch.object(qualification, "run", side_effect=[self.certificates, self.badging]):
            with self.assertRaises(qualification.QualificationError):
                qualification.verify_apk(self.apk, Path("tools"), self.identity, self.native_hash, "arm64-v8a")
        for abi in ("arm64-v8a", "armeabi-v7a"):
            self.write_apk(self.apk, abi=abi)
            with patch.object(qualification, "run", side_effect=[self.certificates, self.badging]):
                qualification.verify_apk(self.apk, Path("tools"), self.identity, self.native_hash, abi)

    def test_metadata_uses_aapt2_for_package_identity(self):
        with patch.object(qualification, "run", return_value=self.badging) as tool:
            qualification.verify_payload(self.apk, Path("tools"), self.identity, self.native_hash, "x86_64")
        command = tool.call_args.args[0]
        self.assertEqual(["dump", "badging", str(self.apk)], command[1:])
        self.assertTrue(command[0].endswith("aapt2"))

    def prepare_inputs(self):
        directory = self.root / "build/emulator-apks"
        directory.mkdir(parents=True, exist_ok=True)
        names = ("WearTAK-Plugin-Aster-5.9.0-p5.apk", "aster-pilot-peer.apk", "aster-sdk-host-probe.apk")
        records = []
        for name in names:
            path = directory / name
            self.write_apk(path, native=name != "aster-sdk-host-probe.apk")
            records.append(f"{qualification.digest(path)}  build/emulator-apks/{name}\n")
        (self.root / "build/emulator-apks.sha256").write_text("".join(records))
        arm_directory = self.root / "build/qualification-inputs"
        arm_directory.mkdir(exist_ok=True)
        arm_name = "WearTAK-Plugin-Aster-5.9.0-arm64-p5.apk"
        arm_apk = arm_directory / arm_name
        self.write_apk(arm_apk, abi="arm64-v8a")
        armv7_name = "WearTAK-Plugin-Aster-5.9.0-armv7-p5.apk"
        armv7_apk = arm_directory / armv7_name
        self.write_apk(armv7_apk, abi="armeabi-v7a", library=self.armv7_library)
        (self.root / "build/qualification-inputs.sha256").write_text(
            f"{qualification.digest(arm_apk)}  build/qualification-inputs/{arm_name}\n"
            f"{qualification.digest(armv7_apk)}  build/qualification-inputs/{armv7_name}\n",
        )
        (self.root / "build/native-inputs.sha256").write_text(
            f"{self.native_hash}  build/emulator-jni/x86_64/libweartak_aster_spike.so\n"
            f"{self.native_hash}  build/jni/arm64-v8a/libweartak_aster_spike.so\n"
            f"{self.armv7_hash}  build/jni/armeabi-v7a/libweartak_aster_spike.so\n",
        )
        return directory

    def fixture_tool(self, command):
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

    def test_modified_input_fails_before_any_signing(self):
        directory = self.prepare_inputs()
        (directory / "aster-sdk-host-probe.apk").write_bytes(b"substitution")
        with patch.object(qualification, "run") as tools:
            with self.assertRaises(qualification.QualificationError):
                qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
            tools.assert_not_called()

    def test_arm_inputs_and_native_hashes_are_required_before_signing(self):
        for label, abi in (("arm64", "arm64-v8a"), ("armv7", "armeabi-v7a")):
            with self.subTest(abi=abi, case="modified input"):
                self.prepare_inputs()
                arm_apk = self.root / f"build/qualification-inputs/WearTAK-Plugin-Aster-5.9.0-{label}-p5.apk"
                arm_apk.write_bytes(b"substitution")
                with patch.object(qualification, "run") as tools:
                    with self.assertRaises(qualification.QualificationError):
                        qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
                    tools.assert_not_called()

            with self.subTest(abi=abi, case="missing native checksum"):
                self.prepare_inputs()
                native_manifest = self.root / "build/native-inputs.sha256"
                native_manifest.write_text("".join(
                    line for line in native_manifest.read_text().splitlines(keepends=True)
                    if f"build/jni/{abi}/" not in line
                ))
                with patch.object(qualification, "run") as tools:
                    with self.assertRaises(qualification.QualificationError):
                        qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
                    tools.assert_not_called()

    def test_armv7_payload_cannot_substitute_arm64_bytes_before_signing(self):
        self.prepare_inputs()
        apk = self.root / "build/qualification-inputs/WearTAK-Plugin-Aster-5.9.0-armv7-p5.apk"
        self.write_apk(apk, abi="armeabi-v7a")
        manifest = self.root / "build/qualification-inputs.sha256"
        records = qualification.hashes(manifest)
        records["build/qualification-inputs/" + apk.name] = qualification.digest(apk)
        manifest.write_text("".join(f"{digest}  {name}\n" for name, digest in records.items()))

        with patch.object(qualification, "run", side_effect=self.fixture_tool) as tools:
            with self.assertRaisesRegex(qualification.QualificationError, "substituted.*native library"):
                qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
        self.assertTrue(all(call.args[0][1] != "sign" for call in tools.call_args_list))

    def test_wrong_input_package_fails_before_signing(self):
        self.prepare_inputs()
        with patch.object(qualification, "run", side_effect=[
            "", "package: name='wrong.package' versionCode='5' versionName='5.9.0'\n",
        ]) as tools:
            with self.assertRaises(qualification.QualificationError):
                qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
        self.assertTrue(all(call.args[0][1] != "sign" for call in tools.call_args_list))

    def test_fixture_packaging_preserves_hashes_and_marks_nonpublishing(self):
        self.prepare_inputs()

        with patch.object(qualification, "run", side_effect=self.fixture_tool), patch("builtins.print"):
            qualification.package(self.root, Path("tools"), qualification.configuration(ENV), ENV)
        outputs = list((self.root / qualification.OUTPUT).glob("*.apk"))
        self.assertEqual(5, len(outputs))
        for apk in outputs:
            record = json.loads(apk.with_name(apk.name + ".provenance.json").read_text())
            self.assertEqual(qualification.digest(apk), record["sha256"])
            self.assertEqual("qualification", record["channel"])
            self.assertFalse(record["publication"])
            self.assertFalse(record["operational"])
            self.assertFalse(record["watch_installation"])
            if record["package"] == "com.weartak.plugin.aster":
                self.assertEqual("5.9.0-p5+bbbbbbbb", record["version_name"])
            if "arm64-" in apk.name:
                self.assertEqual("arm64-v8a", record["abi"])
            elif "armv7-" in apk.name:
                self.assertEqual("armeabi-v7a", record["abi"])
                with zipfile.ZipFile(apk) as archive:
                    self.assertEqual(self.armv7_library, archive.read("lib/armeabi-v7a/libweartak_aster_spike.so"))


if __name__ == "__main__":
    unittest.main()
