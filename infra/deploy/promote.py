"""Promote an explicitly selected CI or preserved release bundle to the ARM64 host."""

import argparse
import getpass
import hashlib
import json
import os
import re
import shlex
import subprocess
import tempfile
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

WORKFLOW = ".github/workflows/verify-release.yml"
HOSTNAME = r"(?:[a-z0-9][a-z0-9-]*\.)+[a-z][a-z0-9-]+"


def verify_run(run, repo, run_id, branch, revision):
    repo = repo.casefold()
    if (
        run.get("id") != run_id
        or (run.get("repository") or {}).get("full_name", "").casefold() != repo
        or (run.get("head_repository") or {}).get("full_name", "").casefold() != repo
        or run.get("head_branch") != branch
        or run.get("head_sha") != revision
        or run.get("path", "").partition("@")[0] != WORKFLOW
        or run.get("event") not in {"push", "workflow_dispatch"}
    ):
        raise ValueError("Uruchomienie nie odpowiada repozytorium, gałęzi, commitowi lub workflow.")
    if run.get("status") != "completed" or run.get("conclusion") != "success":
        raise ValueError("Workflow musi zakończyć się pomyślnie przed promocją.")


def github_request(repo, path, token):
    request = Request(
        f"https://api.github.com/repos/{repo}/actions/{path}",
        headers={
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
        },
    )
    # The artifact download redirects to signed storage. Keep the token on the API request.
    request.add_unredirected_header("Authorization", f"Bearer {token}")
    return urlopen(request, timeout=60)  # noqa: S310 - fixed HTTPS origin


def download_bundle(args, token, destination):
    with github_request(args.repo, f"runs/{args.run}", token) as response:
        verify_run(json.load(response), args.repo, args.run, args.branch, args.sha)
    name = f"calorie-arm64-{args.sha}"
    query = urlencode({"name": name, "per_page": 100})
    with github_request(args.repo, f"runs/{args.run}/artifacts?{query}", token) as response:
        artifacts = [
            item
            for item in json.load(response)["artifacts"]
            if item["name"] == name and not item["expired"]
        ]
    if len(artifacts) != 1:
        raise ValueError("Uruchomienie musi zawierać jeden aktywny artefakt ARM64.")

    artifact = artifacts[0]
    digest = artifact.get("digest")
    if not isinstance(digest, str) or re.fullmatch(r"sha256:[0-9a-f]{64}", digest) is None:
        raise ValueError("GitHub nie zwrócił sumy SHA256 artefaktu.")
    checksum = hashlib.sha256()
    with github_request(args.repo, f"artifacts/{int(artifact['id'])}/zip", token) as response:
        with destination.open("wb") as file:
            while chunk := response.read(1024 * 1024):
                checksum.update(chunk)
                file.write(chunk)
    if f"sha256:{checksum.hexdigest()}" != digest:
        raise ValueError("Suma pobranego archiwum różni się od sumy GitHub.")


def verify_preserved_bundle(args):
    checksum = hashlib.sha256()
    with args.bundle.open("rb") as file:
        while chunk := file.read(1024 * 1024):
            checksum.update(chunk)
    if checksum.hexdigest() != args.bundle_sha256:
        raise ValueError("Suma archiwum różni się od zatwierdzonej sumy wydania.")


def promote(args, bundle):
    known_hosts = args.known_hosts.resolve(strict=True).as_posix()
    if any(character in known_hosts for character in '\r\n"'):
        raise ValueError("Ścieżka do pliku known_hosts zawiera niedozwolony znak.")
    options = [
        "-F",
        "none",
        "-o",
        "StrictHostKeyChecking=yes",
        "-o",
        f'UserKnownHostsFile="{known_hosts}"',
        "-o",
        "GlobalKnownHostsFile=none",
        "-o",
        "BatchMode=yes",
        "-o",
        "IdentitiesOnly=yes",
        "-o",
        "ConnectTimeout=15",
        "-i",
        str(args.identity.resolve(strict=True)),
    ]
    ssh = ["ssh", *options, args.ssh_target]
    source = str(args.run) if args.run is not None else "release"
    prepare = (
        'set -eu; umask 077; test -r "$HOME/calorie/state/runtime.env"; '
        'mkdir -p "$HOME/calorie/releases"; '
        f'mktemp -d "$HOME/calorie/releases/{args.sha}-{source}.XXXXXXXX"'
    )
    release = subprocess.check_output([*ssh, prepare], text=True).strip()
    if re.fullmatch(
        rf"/[A-Za-z0-9_./-]+/calorie/releases/{args.sha}-{source}\.[A-Za-z0-9]{{8}}",
        release,
    ) is None:
        raise ValueError("Serwer nie zwrócił katalogu tego wydania.")

    remote_bundle = f"{args.ssh_target}:{release}/bundle.zip"
    subprocess.run(["scp", *options, str(bundle), remote_bundle], check=True)
    install = (
        f"set -eu; umask 077; cd {shlex.quote(release)}; "
        "unzip -q bundle.zip; sha256sum --check SHA256SUMS; "
        'bash infra/deploy/deploy.sh "$HOME/calorie/state/runtime.env" '
        f"{shlex.quote(args.public_host)} {args.sha} --hold-gateway"
    )
    activate = (
        'set -eu; umask 077; state="$HOME/calorie/state"; '
        'exec 9>"$state/deploy.lock"; flock -w 15 9; '
        f'test "$(cat "$state/current-release-directory")" = {shlex.quote(release)}; '
        f'test "$(cat "$state/current-revision")" = {args.sha}; '
        'test ! -e "$state/deploying-revision"; test ! -e "$state/recovery-pending"; '
        f'. {shlex.quote(release + "/infra/deploy/state.sh")}; '
        'CALORIE_GATEWAY_DIR="$state/gateway"; '
        f"CALORIE_RELEASE={args.sha}; open_gateway"
    )
    try:
        subprocess.run([*ssh, install], check=True)
        verify_public_host(args.public_host, held=True)
        subprocess.run([*ssh, "bash", "-c", shlex.quote(activate)], check=True)
        verify_public_host(args.public_host)
    except (OSError, ValueError, subprocess.CalledProcessError):
        # A transport error can follow successful activation. Close only this
        # release so late failure cannot disable a concurrent promotion.
        close = (
            'set -eu; state="$HOME/calorie/state"; '
            'exec 9>"$state/deploy.lock"; flock -w 15 9; '
            'if [ -f "$state/current-release-directory" ] && '
            f'[ "$(cat "$state/current-release-directory")" = {shlex.quote(release)} ]; '
            'then rm -f -- "$state/gateway/ready"; fi'
        )
        try:
            subprocess.run([*ssh, close], check=True)
        except (OSError, subprocess.CalledProcessError) as close_error:
            raise ValueError("Public verification failed and the release gate could not be confirmed closed.") from close_error
        raise


def verify_public_host(public_host, *, held=False):
    origin = f"https://{public_host}"
    discovery = "/realms/kalorie/.well-known/openid-configuration"
    paths = ("/health/live", "/health/ready") if held else ("/health/live", "/health/ready", discovery)
    for path in paths:
        with urlopen(origin + path, timeout=20) as response:
            if response.geturl() != origin + path:
                raise ValueError("Publiczny test HTTPS został przekierowany.")
            data = json.load(response)
            expected = (
                data.get("issuer") == origin + "/realms/kalorie"
                if path == discovery
                else data.get("status") == "ok"
            )
            if not expected:
                raise ValueError(f"Publiczny test nie przeszedł dla {path}.")
    if held:
        for path in ("/api/v1/privacy", discovery):
            try:
                with urlopen(origin + path, timeout=20):
                    raise ValueError(f"Brama wydała przedwcześnie publiczną odpowiedź dla {path}.")
            except HTTPError as error:
                if error.code != 503 or error.geturl() != origin + path:
                    raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", default="Roseru/racje-i-kalorie")
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--run", type=int, help="Numer ID zatwierdzonego uruchomienia CI")
    source.add_argument("--bundle", type=Path, help="Zachowane archiwum ZIP zatwierdzonego wydania")
    parser.add_argument("--bundle-sha256", help="SHA256 archiwum z zatwierdzonego SHA256SUMS wydania")
    parser.add_argument("--branch", help="Nazwa gałęzi zatwierdzonego runu")
    parser.add_argument("--sha", required=True, help="Pełny SHA commita")
    parser.add_argument("--ssh-target", required=True, help="login@host, port 22")
    parser.add_argument("--identity", type=Path, required=True)
    parser.add_argument("--known-hosts", type=Path, required=True)
    parser.add_argument("--public-host", required=True)
    args = parser.parse_args()
    if (
        re.fullmatch(r"[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+", args.repo) is None
        or re.fullmatch(r"[0-9a-f]{40}", args.sha) is None
        or re.fullmatch(r"[a-zA-Z0-9_][a-zA-Z0-9_-]*@[a-zA-Z0-9][a-zA-Z0-9.-]*", args.ssh_target)
        is None
        or re.fullmatch(HOSTNAME, args.public_host) is None
    ):
        parser.error("Podaj poprawny run, repozytorium, pełny SHA oraz adresy hosta.")

    if args.run is not None:
        if args.run <= 0 or not args.branch or args.bundle_sha256:
            parser.error("--run wymaga --branch i dodatniego ID uruchomienia CI.")
    elif args.branch or re.fullmatch(r"[0-9a-f]{64}", args.bundle_sha256 or "") is None:
        parser.error("--bundle wymaga --bundle-sha256 z zatwierdzonego wydania.")

    try:
        if args.bundle is not None:
            verify_preserved_bundle(args)
            promote(args, args.bundle)
        else:
            token = os.environ.pop("GITHUB_TOKEN", "") or getpass.getpass("Token GitHub Actions (odczyt): ")
            if not token:
                parser.error("Podaj token GitHub z prawem odczytu Actions dla repozytorium.")
            with tempfile.TemporaryDirectory(prefix="calorie-promotion-") as work:
                bundle = Path(work) / "bundle.zip"
                download_bundle(args, token, bundle)
                promote(args, bundle)
    except URLError as error:
        # A failed storage redirect can contain a signed URL. Print only the status.
        parser.exit(1, f"Błąd żądania HTTPS ({getattr(error, 'code', 'połączenie')}).\n")
    except subprocess.CalledProcessError:
        parser.exit(1, "Przesłanie lub zdalne wdrożenie nie powiodło się. Sprawdź log SSH.\n")
    except (OSError, ValueError) as error:
        parser.exit(1, f"Promocja przerwana. {error}\n")
    print(f"Wdrożono {args.sha} i sprawdzono publiczny HTTPS na {args.public_host}.")


if __name__ == "__main__":
    main()
