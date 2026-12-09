"""Verify an approved Android candidate and deliver one artifact to its release channel."""

import argparse
import hashlib
import http.client
import json
import os
import re
import subprocess
from contextlib import nullcontext
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import quote, urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener


APPLICATION_ID = "pl.roseru.kalorie.play"
FILES = {"apk": "Racje-i-Kalorie.apk", "play": "Racje-i-Kalorie.aab"}
SHA256 = r"[0-9a-f]{64}"
VERSION = r"[0-9]+\.[0-9]+\.[0-9]+"
GITHUB_REPO = r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+"
TRACK = r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}"
GOOGLE = "https://androidpublisher.googleapis.com"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def candidate(directory, channel, revision, version, expected_manifest_sha):
    manifest_path = directory / "RELEASE.json"
    require(re.fullmatch(r"[a-f0-9]{40}", revision), "Expected a full approved source SHA.")
    require(re.fullmatch(VERSION, version), "Expected a version in X.Y.Z format.")
    require(re.fullmatch(SHA256, expected_manifest_sha) and
            sha256(manifest_path) == expected_manifest_sha, "RELEASE.json differs from its approved SHA-256.")
    metadata = json.loads(manifest_path.read_text(encoding="utf-8"))
    require(metadata["schema_version"] == 1 and metadata["application_id"] == APPLICATION_ID and
            metadata["revision"] == revision and metadata["version_name"] == version and
            type(metadata["version_code"]) is int and 59 < metadata["version_code"] <= 2100000000,
            "The release manifest has unexpected candidate metadata.")
    apk_cert = metadata["app_signing_cert_sha256"]
    upload_cert = metadata["upload_cert_sha256"]
    require(re.fullmatch(SHA256, apk_cert) and re.fullmatch(SHA256, upload_cert) and apk_cert != upload_cert,
            "Unexpected Android signing fingerprints.")
    artifact = directory / FILES[channel]
    digest = metadata["artifact_sha256"][artifact.name]
    require(re.fullmatch(SHA256, digest) and sha256(artifact) == digest, f"Unexpected digest for {artifact.name}.")
    return artifact, metadata, digest


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, file, code, message, headers, new_url):
        return None


def play_request(method, path, *, payload=None, bundle=None):
    headers = {
        "Authorization": "Bearer " + os.environ["PLAY_ACCESS_TOKEN"],
        "Accept": "application/json",
    }
    data = None
    upload = "/upload" if bundle else ""
    if bundle:
        headers["Content-Type"] = "application/octet-stream"
        headers["Content-Length"] = str(bundle.stat().st_size)
    elif payload is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(payload).encode()
    url = f"{GOOGLE}{upload}/androidpublisher/v3/applications/{APPLICATION_ID}/edits{path}"
    try:
        with bundle.open("rb") if bundle else nullcontext() as body:
            request = Request(url, data=body if bundle else data, headers=headers, method=method)
            with build_opener(NoRedirect).open(request, timeout=180) as response:
                body = response.read()
                return json.loads(body) if body else {}
    except HTTPError as exc:
        raise ValueError(f"Play API {method} {path} returned HTTP {exc.code}. Check the Play Console.") from None
    except (OSError, http.client.HTTPException) as exc:
        raise ValueError(f"Play API {method} {path} did not return a confirmed result. "
                         "Read the Console or rerun candidate verification before retrying.") from exc


def play_release(artifact, metadata, digest, track, status, *, request=play_request):
    version = metadata["version_code"]
    version_string = str(version)
    edit_id = request("POST", "", payload={})["id"]
    edit = "/" + quote(edit_id, safe="")
    track_path = f"{edit}/tracks/{quote(track, safe='')}"
    commit_attempted = False
    try:
        snapshot = request("GET", track_path)
        require(snapshot["track"] == track, "Play returned a different track.")
        releases = snapshot.get("releases", [])
        current = [release for release in releases if version_string in release.get("versionCodes", [])]
        bundles = [item for item in request("GET", f"{edit}/bundles").get("bundles", [])
                   if item["versionCode"] == version]
        require(not bundles or len(bundles) == 1 and bundles[0]["sha256"].lower() == digest,
                "Play already holds different AAB bytes for this versionCode.")
        if len(current) == 1 and bundles and current[0]["versionCodes"] == [version_string] and (
            current[0]["status"] == status or status == "draft" and current[0]["status"] == "completed"
        ):
            return {"result": "already_assigned", "track_status": current[0]["status"]}

        older = [item for item in releases if item not in current]
        require(len(current) <= 1 and all(item["versionCodes"] == [version_string] and
                                          item["status"] == "draft" for item in current),
                "This candidate is already part of a different release or active rollout.")
        require(all(item["status"] == "completed" for item in older),
                "The target track has an existing draft, paused or staged rollout.")
        require(all(int(code) < version for item in older for code in item["versionCodes"]),
                "The candidate must have a higher versionCode than releases on the selected track.")
        if not bundles:
            uploaded = request("POST", f"{edit}/bundles?uploadType=media", bundle=artifact)
            require(uploaded["versionCode"] == version and uploaded["sha256"].lower() == digest,
                    "The versionCode or digest received by Play differs from the approved AAB.")

        release = {"name": metadata["version_name"], "versionCodes": [version_string], "status": status}
        proposed = [*older, release] if status == "draft" else [release]
        result = request("PUT", track_path, payload={"track": track, "releases": proposed})
        require(result["track"] == track and any(
            item["status"] == status and item["versionCodes"] == [version_string]
            for item in result.get("releases", [])
        ), "Play did not stage the expected release in the requested track.")
        request("POST", f"{edit}:validate")
        query = urlencode({"changesInReviewBehavior": "ERROR_IF_IN_REVIEW"})
        commit_attempted = True
        confirmation = request("POST", f"{edit}:commit?{query}")
        require(confirmation.get("id") == edit_id, "Play returned an unexpected commit confirmation.")
        return {"result": "edit_committed", "track_status": status}
    finally:
        if not commit_attempted:
            request("DELETE", edit)


def gh(*args, parse=False):
    result = subprocess.check_output(("gh", *args), encoding="utf-8")
    return json.loads(result) if parse else result


def public_apk(artifact, metadata, digest, repo, *, run_gh=gh):
    require(re.fullmatch(GITHUB_REPO, repo), "Expected an owner/repository name for Android downloads.")
    target = run_gh("api", f"repos/{repo}", parse=True)
    require(target["visibility"] == "public", "The download repository must allow anonymous access.")
    version = metadata["version_name"]
    tag = f"apk-v{version}"
    apk_cert = metadata["app_signing_cert_sha256"]
    title = f"Racje i Kalorie {version}"
    notes = (
        "Pobierz plik Racje-i-Kalorie.apk na telefon z Androidem i otwórz go. "
        "Jeśli telefon poprosi o zezwolenie na instalację z przeglądarki, "
        "zezwól dla tej instalacji i wyłącz uprawnienie po jej zakończeniu.\n\n"
        f"SHA-256 APK `{digest}`\n\n"
        f"SHA-256 certyfikatu aplikacji `{apk_cert}`"
    )
    checksum = artifact.with_name("SHA256SUMS")
    checksum.write_text(f"{digest}  {artifact.name}\n", encoding="utf-8")
    releases = run_gh("api", "--paginate", "--slurp", f"repos/{repo}/releases?per_page=100", parse=True)
    existing = [release for page in releases for release in page if release["tag_name"] == tag]
    require(len(existing) < 2, "Duplicate public release or draft for this version.")
    if not existing:
        refs = run_gh("api", f"repos/{repo}/git/matching-refs/tags/{tag}", parse=True)
        require(all(ref["ref"] != f"refs/tags/{tag}" for ref in refs), "Public version tag is already in use.")
        target_revision = (metadata["revision"] if repo.casefold() == os.environ["GITHUB_REPOSITORY"].casefold()
                           else target["default_branch"])
        release = run_gh("api", "--method", "POST", f"repos/{repo}/releases",
                         "-f", f"tag_name={tag}", "-f", f"name={title}", "-f", f"body={notes}",
                         "-f", f"target_commitish={target_revision}",
                         "-F", "draft=true", parse=True)
    else:
        release = existing[0]
    require(release["body"] == notes, "The existing public release is owned by a different candidate.")
    assets = {asset["name"]: asset for asset in release["assets"]}
    allowed = {artifact.name: artifact, checksum.name: checksum}
    require(set(assets).issubset(allowed), "Unexpected assets in the public release.")
    for name, path in allowed.items():
        if name in assets:
            require(assets[name].get("digest") == f"sha256:{sha256(path)}",
                    f"The published or staged asset {name} has a different SHA-256.")
        else:
            require(release["draft"], "An existing public release is missing a verified asset.")
            run_gh("release", "upload", tag, str(path), "--repo", repo)
    if release["draft"]:
        verified = run_gh("api", f"repos/{repo}/releases/{int(release['id'])}/assets", parse=True)
        require({item["name"]: item.get("digest") for item in verified} ==
                {name: f"sha256:{sha256(path)}" for name, path in allowed.items()},
                "The draft's staged assets do not match the approval.")
        run_gh("release", "edit", tag, "--repo", repo, "--draft=false")
    download = f"https://github.com/{repo}/releases/download/{tag}/{artifact.name}"
    with artifact.with_name("public-download.apk").open("wb") as file:
        subprocess.run(("curl", "--disable", "--fail", "--silent", "--show-error", "--location",
                        "--proto", "=https", "--proto-redir", "=https",
                        "--retry", "3", "--retry-all-errors", "--max-time", "180", download),
                       stdout=file, check=True)
    require(sha256(artifact.with_name("public-download.apk")) == digest,
            "The anonymous download did not match the approved APK.")
    return {"result": "anonymous_apk_verified", "download_url": download}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("channel", choices=FILES)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--version", required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--manifest-sha256", required=True)
    parser.add_argument("--track")
    parser.add_argument("--status", choices=["draft", "completed"], default="draft")
    parser.add_argument("--execute", action="store_true")
    args = parser.parse_args()
    try:
        artifact, metadata, digest = candidate(args.directory, args.channel, args.revision, args.version,
                                               args.manifest_sha256)
        evidence = {
            "application_id": APPLICATION_ID, "revision": args.revision, "version_name": args.version,
            "version_code": metadata["version_code"], "artifact_sha256": digest,
            "release_workflow_run": os.getenv("GITHUB_RUN_ID"),
        }
        if args.channel == "play":
            require(args.track and re.fullmatch(TRACK, args.track), "Use the Play track ID from the Console.")
            evidence.update(track=args.track, requested_track_status=args.status)
        if not args.execute:
            result = {"result": "candidate_verified_locally"}
        elif args.channel == "play":
            require(args.track in os.environ["CALORIE_PLAY_TRACKS"].split(),
                    "This Play track is outside the configured delivery grant.")
            result = play_release(artifact, metadata, digest, args.track, args.status)
        else:
            result = public_apk(artifact, metadata, digest, os.environ["CALORIE_PUBLIC_DOWNLOAD_REPO"])
        evidence.update(result)
        report = json.dumps(evidence, indent=2)
        (args.directory / "delivery.json").write_text(report + "\n", encoding="utf-8")
        print(report)
    except (KeyError, OSError, TypeError, ValueError, subprocess.SubprocessError) as exc:
        parser.exit(1, f"Delivery failed: {exc}\n")


if __name__ == "__main__":
    main()
