"""Pair a signed Play artifact with the successful ARM64 CI run before drafting."""

import hashlib
import json
import os
import sys
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "infra" / "deploy"))
from promote import download_bundle  # noqa: E402


def main(destination: Path) -> None:
    revision = os.environ["GITHUB_SHA"]
    repo = os.environ["GITHUB_REPOSITORY"]
    token = os.environ["GH_TOKEN"]
    android_run = int(os.environ["GITHUB_RUN_ID"])
    backend_run = int(os.environ["BACKEND_RUN"])
    args = SimpleNamespace(
        sha=revision, repo=repo, run=backend_run, branch=os.environ["GITHUB_REF_NAME"]
    )
    backend = destination / f"calorie-arm64-{revision}.zip"
    download_bundle(args, token, backend)

    android = destination / "Racje-i-Kalorie.aab"
    manifest = destination / "RELEASE.json"
    manifest.write_text(
        json.dumps(
            {
                "revision": revision,
                "ref": args.branch,
                "application_id": "pl.roseru.kalorie.play",
                "version_code": int(os.environ["VERSION_CODE"]),
                "version_name": os.environ["VERSION_NAME"],
                "android_signing_run": android_run,
                "backend_verification_run": backend_run,
                "upload_cert_sha256": os.environ["CALORIE_UPLOAD_CERT_SHA256"].replace(":", "").lower(),
                "api_base_url": os.environ["ORG_GRADLE_PROJECT_CALORIE_API_BASE_URL"],
                "oidc_issuer": os.environ["ORG_GRADLE_PROJECT_CALORIE_OIDC_ISSUER"],
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    with (destination / "SHA256SUMS").open("w", encoding="utf-8") as checksums:
        for path in (manifest, android, backend):
            with path.open("rb") as file:
                checksums.write(f"{hashlib.file_digest(file, 'sha256').hexdigest()}  {path.name}\n")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
