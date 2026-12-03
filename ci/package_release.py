"""Verify canonical release APK before exposing it as an installable CI artifact."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

EXPECTED_SIGNER = "1579b600cd84e619e76a91c2db6b031938c999bc2aad926b9a51ec2b166d348d"
EXPECTED_PACKAGE = "com.weartak.plugin.somewearlabs"
BASE_VERSION = "5.9.0"


def pipeline_version_name(pipeline_iid, commit_sha):
    return f"{BASE_VERSION}-p{pipeline_iid}+{commit_sha[:8]}"


def verify_metadata(certificates, badging, pipeline_iid, commit_sha):
    if not re.fullmatch(r"[1-9][0-9]*", pipeline_iid) or int(pipeline_iid) > 2147483647:
        raise ValueError("Invalid CI pipeline version code")
    if not re.fullmatch(r"[0-9a-f]{40}", commit_sha):
        raise ValueError("Invalid source commit SHA")
    signers = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]+)$",
                        certificates, re.MULTILINE)
    if [value.lower() for value in signers] != [EXPECTED_SIGNER]:
        raise ValueError("APK must have exactly the approved production signer")
    package = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'",
                        badging, re.MULTILINE)
    if not package or package.groups() != (
            EXPECTED_PACKAGE, pipeline_iid, pipeline_version_name(pipeline_iid, commit_sha)):
        raise ValueError("Unexpected release package, version or pipeline version code")
    if re.search(r"^application-debuggable(?:\s|$)", badging, re.MULTILINE):
        raise ValueError("Debuggable APK is not a production-signed release artifact")
    return f"WearTAK-Plugin-Somewear-{BASE_VERSION}-p{pipeline_iid}.apk"


def main():
    source = Path("app/build/outputs/apk/release/app-release.apk")
    if not source.is_file():
        raise ValueError("Release APK missing")
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "34.0.0"
    certificates = subprocess.check_output(
        [str(tools / "apksigner"), "verify", "--print-certs", str(source)], text=True)
    badging = subprocess.check_output([str(tools / "aapt2"), "dump", "badging", str(source)], text=True)
    sha = os.environ["CI_COMMIT_SHA"]
    pipeline_iid = os.environ["CI_PIPELINE_IID"]
    name = verify_metadata(certificates, badging, pipeline_iid, sha)
    output = Path("artifacts")
    output.mkdir(exist_ok=True)
    destination = output / name
    shutil.copyfile(source, destination)
    digest = hashlib.sha256(destination.read_bytes()).hexdigest()
    (output / "verified-apk.sha256").write_text(f"{digest}  {name}\n", encoding="utf-8")
    provenance = {
        "apk": name, "sha256": digest, "signerSha256": EXPECTED_SIGNER,
        "package": EXPECTED_PACKAGE, "versionName": pipeline_version_name(pipeline_iid, sha),
        "versionCode": int(pipeline_iid),
        "commitSha": sha, "pipelineId": os.environ["CI_PIPELINE_ID"],
        "pipelineUrl": os.environ["CI_PIPELINE_URL"], "jobId": os.environ["CI_JOB_ID"],
        "operational": False, "scope": "Production-signed telemetry-only development build",
    }
    (output / "provenance.json").write_text(json.dumps(provenance, indent=2) + "\n", encoding="utf-8")
    print(f"Verified {name}: SHA256={digest}, signer={EXPECTED_SIGNER}")


if __name__ == "__main__":
    main()
