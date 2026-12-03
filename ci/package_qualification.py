"""Sign validated main-pipeline emulator fixtures; never publish or install them."""
# SPDX-License-Identifier: GPL-3.0-or-later
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

SIGNER = "1579b600cd84e619e76a91c2db6b031938c999bc2aad926b9a51ec2b166d348d"
OUTPUT = Path("build/qualification-apks")
LIBRARY = "libweartak_aster_spike.so"


class QualificationError(Exception):
    pass


def configuration(env):
    expected = {
        "CI_SERVER_HOST": "git.tak.gov",
        "CI_PROJECT_PATH": "weartak-plugins/weartak-plugin-aster",
        "CI_PROJECT_ID": "6988",
        "CI_COMMIT_BRANCH": "main",
        "CI_DEFAULT_BRANCH": "main",
        "CI_COMMIT_REF_PROTECTED": "true",
        "ASTER_SIGNED_QUALIFICATION": "true",
    }
    if any(env.get(key) != value for key, value in expected.items()):
        raise QualificationError("Qualification signing requires explicitly selected protected canonical main.")
    if env.get("CI_PIPELINE_SOURCE") not in ("web", "api"):
        raise QualificationError("Qualification signing requires an explicit web/API pipeline, not push/MR.")
    for key in ("CI_PIPELINE_ID", "CI_PIPELINE_IID", "CI_JOB_ID"):
        if not re.fullmatch(r"[1-9][0-9]*", env.get(key, "")):
            raise QualificationError(f"Invalid {key}.")
    if not re.fullmatch(r"[0-9a-f]{40}", env.get("CI_COMMIT_SHA", "")):
        raise QualificationError("Invalid qualification source SHA.")
    if "CI_COMMIT_SHORT_SHA" in env and env["CI_COMMIT_SHORT_SHA"] != env["CI_COMMIT_SHA"][:8]:
        raise QualificationError("Qualification short SHA does not match source SHA.")
    return {
        "source_sha": env["CI_COMMIT_SHA"],
        "pipeline_id": env["CI_PIPELINE_ID"],
        "pipeline_iid": env["CI_PIPELINE_IID"],
        "job_id": env["CI_JOB_ID"],
    }


def run(command):
    result = subprocess.run(command, capture_output=True, text=True, check=False)
    if result.returncode != 0:
        raise QualificationError(f"{Path(command[0]).name} failed; tool output withheld to protect signing inputs.")
    return result.stdout


def digest(path):
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(65536), b""):
            value.update(chunk)
    return value.hexdigest()


def hashes(path):
    records = {}
    for line in path.read_text().splitlines():
        fields = line.split(maxsplit=1)
        if len(fields) != 2:
            raise QualificationError("Malformed artifact checksum.")
        value, name = fields
        if not re.fullmatch(r"[0-9a-f]{64}", value) or name in records:
            raise QualificationError("Invalid or duplicate artifact checksum.")
        records[name] = value
    return records


def verify_apk(apk, tools, identity, native_hash, abi):
    certificates = run([str(tools / "apksigner"), "verify", "--print-certs", str(apk)])
    signers = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]+)$", certificates, re.M)
    if [value.lower() for value in signers] != [SIGNER]:
        raise QualificationError("Qualification certificate differs from the pinned canonical core certificate.")
    verify_payload(apk, tools, identity, native_hash, abi)


def verify_payload(apk, tools, identity, native_hash, abi):
    badging = run([str(tools / "aapt2"), "dump", "badging", str(apk)])
    package = re.match(r"package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", badging)
    if package is None or package.groups() != identity:
        raise QualificationError("Unexpected qualification package/version.")
    with zipfile.ZipFile(apk) as archive:
        libraries = [name for name in archive.namelist() if name.startswith("lib/") and name.endswith(".so")]
        if native_hash is None:
            if libraries:
                raise QualificationError("SDK-only host probe unexpectedly contains native libraries.")
        elif (
            abi is None or
            {name.split("/")[1] for name in libraries} != {abi} or
            f"lib/{abi}/{LIBRARY}" not in libraries
        ):
            raise QualificationError("Qualification fixture contains an unexpected native ABI.")
        elif hashlib.sha256(archive.read(f"lib/{abi}/{LIBRARY}")).hexdigest() != native_hash:
            raise QualificationError("Signing changed or substituted the validated native library.")
        if identity[0] == "com.weartak.plugin.aster":
            for name in ("assets/legal/LICENSE", "assets/legal/native-dependencies/inventory.json"):
                if name not in archive.namelist():
                    raise QualificationError("Qualification APK is missing required legal assets.")


def package(root, tools, state, env):
    inputs = hashes(root / "build/emulator-apks.sha256")
    qualification_inputs = hashes(root / "build/qualification-inputs.sha256")
    inputs.update(qualification_inputs)
    native = hashes(root / "build/native-inputs.sha256")
    native_x86_64 = native.get("build/emulator-jni/x86_64/libweartak_aster_spike.so")
    native_arm64 = native.get("build/jni/arm64-v8a/libweartak_aster_spike.so")
    native_armv7 = native.get("build/jni/armeabi-v7a/libweartak_aster_spike.so")
    if native_x86_64 is None or native_arm64 is None or native_armv7 is None:
        raise QualificationError("Missing validated emulator, ARM64 or ARMv7 native checksum.")
    iid = state["pipeline_iid"]
    version_name = f"5.9.0-p{iid}+{state['source_sha'][:8]}"
    specs = [
        (f"build/emulator-apks/WearTAK-Plugin-Aster-5.9.0-p{iid}.apk",
         f"WearTAK-Plugin-Aster-5.9.0-qualification-p{iid}.apk",
         ("com.weartak.plugin.aster", iid, version_name), native_x86_64, "x86_64"),
        (f"build/emulator-apks/aster-pilot-peer.apk", f"aster-pilot-peer-qualification-p{iid}.apk",
         ("com.weartak.aster.eval", "1", "0.1-evaluation"), native_x86_64, "x86_64"),
        (f"build/emulator-apks/aster-sdk-host-probe.apk", f"aster-sdk-host-probe-qualification-p{iid}.apk",
         ("com.weartak.plugin.aster.hosttest", "1", "0.1.0-test"), None, None),
        (f"build/qualification-inputs/WearTAK-Plugin-Aster-5.9.0-arm64-p{iid}.apk",
         f"WearTAK-Plugin-Aster-5.9.0-arm64-qualification-p{iid}.apk",
         ("com.weartak.plugin.aster", iid, version_name), native_arm64, "arm64-v8a"),
        (f"build/qualification-inputs/WearTAK-Plugin-Aster-5.9.0-armv7-p{iid}.apk",
         f"WearTAK-Plugin-Aster-5.9.0-armv7-qualification-p{iid}.apk",
         ("com.weartak.plugin.aster", iid, version_name), native_armv7, "armeabi-v7a"),
    ]
    for name in ("WEARTAK_RELEASE_KEYSTORE_FILE", "RELEASE_STORE_PASSWORD", "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD"):
        if not env.get(name):
            raise QualificationError(f"Missing protected signing input: {name}.")
    for relative, _, _, _, _ in specs:
        source = root / relative
        if source.is_symlink() or not source.is_file() or digest(source) != inputs.get(relative):
            raise QualificationError("Qualification input differs from validated pipeline artifact.")
    for relative, _, identity, native_hash, abi in specs:
        source = root / relative
        run([str(tools / "apksigner"), "verify", str(source)])
        verify_payload(source, tools, identity, native_hash, abi)
    output = root / OUTPUT
    output.mkdir(parents=True, exist_ok=False)
    for relative, name, identity, native_hash, abi in specs:
        source = root / relative
        apk = output / name
        run([
            str(tools / "apksigner"), "sign",
            "--ks", env["WEARTAK_RELEASE_KEYSTORE_FILE"], "--ks-key-alias", env["RELEASE_KEY_ALIAS"],
            "--ks-pass", "env:RELEASE_STORE_PASSWORD", "--key-pass", "env:RELEASE_KEY_PASSWORD",
            "--v4-signing-enabled", "false", "--out", str(apk), str(source),
        ])
        verify_apk(apk, tools, identity, native_hash, abi)
        sha = digest(apk)
        (output / (name + ".sha256")).write_text(f"{sha}  {name}\n")
        (output / (name + ".provenance.json")).write_text(json.dumps({
            **state, "package": identity[0], "version_code": identity[1], "version_name": identity[2],
            "signer_sha256": SIGNER, "sha256": sha, "channel": "qualification",
            "source_apk_sha256": inputs[relative], "abi": abi,
            "operational": False, "publication": False, "watch_installation": False,
        }, indent=2) + "\n")
    print("Verified matching-certificate emulator qualification APKs; not published or installed.")


def main():
    state = configuration(os.environ)
    root = Path(run(["git", "rev-parse", "--show-toplevel"]).strip())
    if run(["git", "rev-parse", "HEAD"]).strip() != state["source_sha"]:
        raise QualificationError("Qualification checkout differs from pipeline source.")
    if sys.argv[1:] == ["--check-scope"]:
        print("Protected canonical qualification scope verified.")
        return 0
    if sys.argv[1:]:
        raise QualificationError("Unknown qualification argument.")
    if not os.environ.get("ANDROID_HOME"):
        raise QualificationError("Missing Android SDK location.")
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/34.0.0"
    package(root, tools, state, os.environ)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except QualificationError as error:
        print(f"Aster qualification failed: {error}", file=sys.stderr)
        sys.exit(1)
