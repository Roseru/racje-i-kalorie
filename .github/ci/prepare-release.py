"""Stage an upload-signed AAB or assemble a verified pair for release."""

import argparse
import base64
import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from urllib.parse import quote

from play_api import APPLICATION_ID, play_request

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "infra" / "deploy"))
from promote import download_bundle, github_request, verify_run  # noqa: E402


APK = "Racje-i-Kalorie.apk"
AAB = "Racje-i-Kalorie.aab"
PLAY_STAGE = "PLAY-UPLOAD.json"
PLAY_PROOF = "PLAY-PROVENANCE.json"
FINGERPRINT = r"[0-9a-f]{64}"


def sha256(path: Path) -> str:
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def release_context():
    return {
        "revision": os.environ["GITHUB_SHA"],
        "ref": os.environ["GITHUB_REF_NAME"],
        "application_id": APPLICATION_ID,
        "version_code": int(os.environ["ORG_GRADLE_PROJECT_CALORIE_VERSION_CODE"]),
        "version_name": os.environ["ORG_GRADLE_PROJECT_CALORIE_VERSION_NAME"],
        "backend_verification_run": int(os.environ["BACKEND_RUN"]),
        "upload_cert_sha256": cert("CALORIE_UPLOAD_CERT_SHA256"),
        "api_base_url": os.environ["ORG_GRADLE_PROJECT_CALORIE_API_BASE_URL"],
        "oidc_issuer": os.environ["ORG_GRADLE_PROJECT_CALORIE_OIDC_ISSUER"],
    }


def backend_args(context):
    return SimpleNamespace(
        sha=context["revision"], repo=os.environ["GITHUB_REPOSITORY"],
        run=context["backend_verification_run"], branch=context["ref"],
    )


def cert(variable):
    fingerprint = os.environ[variable].replace(":", "").lower()
    if not re.fullmatch(FINGERPRINT, fingerprint):
        raise ValueError(f"{variable} must be the hex SHA-256 of a public certificate.")
    return fingerprint


def checksums(directory, artifacts):
    (directory / "SHA256SUMS").write_text(
        "".join(f"{digest}  {name}\n" for name, digest in artifacts.items()), encoding="utf-8"
    )


def stage(destination, context):
    args = backend_args(context)
    with github_request(args.repo, f"runs/{args.run}", os.environ["GH_TOKEN"]) as response:
        verify_run(json.load(response), args.repo, args.run, args.branch, args.sha)
    upload = destination / PLAY_STAGE
    info = {
        **context, "schema_version": 1, "android_signing_run": int(os.environ["GITHUB_RUN_ID"]),
        "aab_sha256": sha256(destination / AAB),
    }
    write_json(upload, info)
    checksums(destination, {upload.name: sha256(upload), AAB: info["aab_sha256"]})


def staged_upload(directory, context):
    manifest = directory / PLAY_STAGE
    approved = os.environ["PLAY_UPLOAD_MANIFEST_SHA256"]
    if not re.fullmatch(FINGERPRINT, approved) or sha256(manifest) != approved:
        raise ValueError("The AAB staging record differs from its approved SHA-256.")
    staged = json.loads(manifest.read_text(encoding="utf-8"))
    if staged["schema_version"] != 1 or any(staged.get(key) != value for key, value in context.items()):
        raise ValueError("The staged bundle and finalization parameters describe different candidates.")
    if not re.fullmatch(FINGERPRINT, staged["aab_sha256"]) or sha256(directory / AAB) != staged["aab_sha256"]:
        raise ValueError("The staged AAB differs from the verified upload-signed file.")
    if type(staged["android_signing_run"]) is not int or staged["android_signing_run"] < 1:
        raise ValueError("Invalid AAB signing run in the staging record.")
    return staged


def play_cert(value):
    fingerprint = value.replace(":", "").lower()
    if re.fullmatch(FINGERPRINT, fingerprint):
        return fingerprint
    if re.fullmatch(r"[A-Za-z0-9+/_-]{43}=?", value):
        return base64.urlsafe_b64decode(value.rstrip("=") + "=").hex()
    return ""


def verify_apk_signature(apk, expected):
    sdk = Path(os.environ["ANDROID_HOME"])
    apksigner = sdk / "build-tools/35.0.0" / ("apksigner.bat" if os.name == "nt" else "apksigner")
    signature = subprocess.check_output(
        [apksigner, "verify", "--verbose", "--print-certs", apk], encoding="utf-8"
    )
    fingerprints = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]+)$",
                              signature, re.MULTILINE)
    if [value.lower() for value in fingerprints] != [expected] or not re.search(
        r"^Verified using v2 scheme .*: true$", signature, re.MULTILINE
    ):
        raise ValueError("The generated APK signature does not match the approved Play app certificate.")


def fetch_play_apk(directory, context, *, request=play_request):
    staged = staged_upload(directory, context)
    fingerprint = cert("CALORIE_APP_SIGNING_CERT_SHA256")
    if fingerprint == context["upload_cert_sha256"]:
        raise ValueError("The upload and Play app signing certificates must be distinct.")
    version = context["version_code"]
    edit = "/" + quote(request("POST", "", payload={})["id"], safe="")
    try:
        bundles = request("GET", f"{edit}/bundles").get("bundles", [])
        found = [item["sha256"].lower() for item in bundles if item["versionCode"] == version]
        if found != [staged["aab_sha256"]]:
            raise ValueError("Play does not report the same SHA-256 for the staged AAB and versionCode.")
    finally:
        request("DELETE", edit)

    path = f"/{version}"
    generated = request("GET", path, resource="generatedApks").get("generatedApks", [])
    ids = {item["generatedUniversalApk"]["downloadId"] for item in generated
           if play_cert(item["certificateSha256Hash"]) == fingerprint and item.get("generatedUniversalApk")}
    if len(ids) != 1 or not next(iter(ids)):
        raise ValueError("Play has not provided one universal APK for the approved app signing certificate.")
    download = quote(ids.pop(), safe="")
    with TemporaryDirectory(dir=directory) as work:
        downloaded = Path(work) / APK
        request("GET", f"{path}/downloads/{download}:download?alt=media",
                resource="generatedApks", destination=downloaded)
        verify_apk_signature(downloaded, fingerprint)
        proof = {
            "source": "google-play-generated-universal",
            "aab_sha256": staged["aab_sha256"],
            "apk_sha256": sha256(downloaded),
            "app_signing_cert_sha256": fingerprint,
            "upload_manifest_sha256": sha256(directory / PLAY_STAGE),
            "apk_verification_run": int(os.environ["GITHUB_RUN_ID"]),
        }
        downloaded.replace(directory / APK)
        write_json(directory / PLAY_PROOF, proof)


def main(destination: Path, *, play_generated=False) -> None:
    context = release_context()
    fingerprint = cert("CALORIE_APP_SIGNING_CERT_SHA256")
    if fingerprint == context["upload_cert_sha256"]:
        raise ValueError("The upload and app signing certificates must be distinct.")
    apk = destination / APK
    aab = destination / AAB
    artifacts = {path.name: sha256(path) for path in (apk, aab)}
    data = {
        "schema_version": 1, **context, "app_signing_cert_sha256": fingerprint,
        "android_signing_run": int(os.environ["GITHUB_RUN_ID"]),
    }
    if play_generated:
        staged = staged_upload(destination, context)
        proof = json.loads((destination / PLAY_PROOF).read_text(encoding="utf-8"))
        if proof != {
            "source": "google-play-generated-universal",
            "aab_sha256": artifacts[AAB],
            "apk_sha256": artifacts[APK],
            "app_signing_cert_sha256": fingerprint,
            "upload_manifest_sha256": sha256(destination / PLAY_STAGE),
            "apk_verification_run": data["android_signing_run"],
        }:
            raise ValueError("The candidate files differ from the APK and AAB verified against Play.")
        data.update(android_signing_run=staged["android_signing_run"], apk_provenance=proof)
    backend = destination / f"calorie-arm64-{context['revision']}.zip"
    download_bundle(backend_args(context), os.environ["GH_TOKEN"], backend)
    artifacts[backend.name] = sha256(backend)
    manifest = destination / "RELEASE.json"
    write_json(manifest, {**data, "artifact_sha256": artifacts})
    checksums(destination, {manifest.name: sha256(manifest), **artifacts})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--operation", choices=["owner-key", "stage-play-upload", "fetch-play-apk",
                                               "finalize-play-generated"], default="owner-key")
    args = parser.parse_args()
    try:
        if args.operation == "stage-play-upload":
            stage(args.destination, release_context())
        elif args.operation == "fetch-play-apk":
            fetch_play_apk(args.destination, release_context())
        else:
            main(args.destination, play_generated=args.operation == "finalize-play-generated")
    except (ValueError, KeyError, OSError, subprocess.SubprocessError) as exc:
        parser.exit(1, f"Android release preparation failed: {exc}\n")
