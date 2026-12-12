"""Verify the effective Android package, network settings and registration copy."""

import argparse
import http.client
import ipaddress
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import tempfile
from pathlib import Path
from urllib.parse import urlsplit
from zipfile import ZipFile


REGISTRATION_COPY = (
    "Utwórz konto",
    "Wyślij kod",
    "Potwierdź kod",
    "Wpisz ośmiocyfrowy kod.",
)
RESERVED_SUFFIXES = {
    "localhost", "local", "internal", "invalid", "test", "example", "onion",
    "alt", "home.arpa", "example.com", "example.org", "example.net", "nip.io",
    "sslip.io", "xip.io", "lvh.me", "localtest.me", "localhost.run", "localdomain",
    "traefik.me", "vcap.me", "localhost.direct", "local.gd", "127-0-0-1.org",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_urls(args):
    api = urlsplit(args.api_base_url)
    hostname = api.hostname or ""
    require(len(hostname) <= 253 and re.fullmatch(
        r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}", hostname
    ), "Expected a fully qualified DNS name.")
    origin = f"https://{hostname}"
    require(args.api_base_url == origin + "/api/v1", "Expected canonical public API URL.")
    require(args.oidc_issuer == origin + "/realms/kalorie", "Unexpected OIDC issuer.")
    if args.mode == "qa":
        require(hostname.endswith(".invalid"), "QA requires a reserved .invalid hostname.")
        require(args.application_id.endswith(".qa") or ".qa." in args.application_id,
                "QA requires a separate application ID.")
    else:
        require(not any(hostname == suffix or hostname.endswith("." + suffix)
                        for suffix in RESERVED_SUFFIXES), "Reserved or temporary hostname.")
    return hostname


def check_live(host, issuer):
    addresses = {info[4][0] for info in socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)}
    require(addresses and all(ipaddress.ip_address(addr).is_global and
                              not ipaddress.ip_address(addr).is_multicast for addr in addresses),
            "The public hostname must resolve exclusively to global unicast addresses.")
    context = ssl.create_default_context()
    protocol = issuer + "/protocol/openid-connect"
    checks = {
        "/health/ready": {"status": "ok"},
        "/realms/kalorie/.well-known/openid-configuration": {
            "issuer": issuer,
            "authorization_endpoint": protocol + "/auth",
            "token_endpoint": protocol + "/token",
            "jwks_uri": protocol + "/certs",
        },
    }
    for path, expected in checks.items():
        for addr in sorted(addresses, key=lambda value: (":" in value, value)):
            try:
                with socket.create_connection((addr, 443), timeout=10) as transport:
                    with context.wrap_socket(transport, server_hostname=host) as tls:
                        connection = http.client.HTTPSConnection(host, timeout=10, context=context)
                        connection.sock = tls
                        connection.request("GET", path, headers={"Accept": "application/json"})
                        response = connection.getresponse()
                        require(response.status == 200, f"Unexpected HTTPS response for {path}.")
                        payload = json.loads(response.read(256 * 1024))
                        require(isinstance(payload, dict) and all(payload.get(key) == value
                                                                  for key, value in expected.items()),
                                f"Unexpected HTTPS payload for {path}.")
                        break
            except ssl.SSLError:
                raise
            except OSError:
                continue
        else:
            raise ValueError(f"No reachable public HTTPS address for {path}.")


def run(*command):
    return subprocess.check_output(command, encoding="utf-8", stderr=subprocess.STDOUT)


def verify_apk(apk, args):
    badging = run(args.aapt2, "dump", "badging", apk)
    package = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'",
                        badging, re.MULTILINE)
    require(package and package.groups() == (args.application_id, args.version_code, args.version_name),
            "The APK application ID, versionCode or versionName differs from the candidate.")
    require("launchable-activity:" in badging, "The APK has no launcher activity.")

    manifest = run(args.aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", apk)
    require(re.search(r":usesCleartextTraffic\([^\n]*\)=false\s*$", manifest, re.MULTILINE),
            "The APK must disable cleartext traffic.")
    require(":networkSecurityConfig(" not in manifest, "The APK contains an alternate TLS configuration.")
    if args.mode == "production":
        require(":debuggable(" not in manifest, "Production APK must be non-debuggable.")

    resources = run(args.aapt2, "dump", "resources", apk)
    require(not re.search(r"\b(raw/[^\n]*\bca\b|raw/development_ca|xml/[^\n]*network_security)",
                          resources, re.IGNORECASE), "The APK contains a local CA or TLS configuration.")
    for resource, expected in (("api_base_url", args.api_base_url), ("oidc_issuer", args.oidc_issuer)):
        values = re.findall(rf"\bstring/{resource}\s*\n((?: +\([^\n]*\n)+)", resources)
        require(len(values) == 1 and values[0].strip() == f'() "{expected}"',
                f"The compiled APK has an unexpected value or overlay for string/{resource}.")

    require("mailpit" not in resources.casefold(), "The APK has Mailpit copy in compiled resources.")
    required = {text.encode("utf-8") for text in REGISTRATION_COPY}
    screen_found = False
    with ZipFile(apk) as archive:
        for name in archive.namelist():
            if re.fullmatch(r"classes\d*\.dex", name):
                dex = archive.read(name)
                require(b"mailpit" not in dex.lower(), "The APK has a Mailpit reference in compiled code.")
                screen_found |= b"/session/NativeAuthDialogKt;" in dex
                required = {text for text in required if text + b"\x00" not in dex}
    require(screen_found and not required, "The compiled APK is missing the registration screen or copy.")


def verify_bundle(bundle, args):
    require(args.bundletool and args.bundletool.is_file(), "--bundletool is required for AAB inspection.")
    tool = ("java", "-jar", args.bundletool)
    run(*tool, "validate", f"--bundle={bundle}")
    with tempfile.TemporaryDirectory() as work:
        apks = Path(work) / "compiled.apks"
        run(*tool, "build-apks", f"--bundle={bundle}", f"--output={apks}", "--mode=universal")
        with ZipFile(apks) as archive:
            apk = Path(archive.extract("universal.apk", work))
        verify_apk(apk, args)


def main():
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    aapt2 = "aapt2.exe" if os.name == "nt" else "aapt2"
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifacts", type=Path, nargs="+")
    parser.add_argument("--application-id", required=True)
    parser.add_argument("--version-code", required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--api-base-url", required=True)
    parser.add_argument("--oidc-issuer", required=True)
    parser.add_argument("--mode", required=True, choices=["qa", "public", "production"])
    parser.add_argument("--bundletool", type=Path)
    parser.add_argument("--aapt2", default=str(Path(sdk) / "build-tools" / "35.0.0" / aapt2)
                        if sdk else shutil.which(aapt2))
    args = parser.parse_args()
    try:
        require(args.aapt2, "Set ANDROID_HOME or specify --aapt2.")
        host = check_urls(args)
        for artifact in args.artifacts:
            if artifact.suffix == ".aab":
                verify_bundle(artifact, args)
            elif artifact.suffix == ".apk":
                verify_apk(artifact, args)
            else:
                raise ValueError(f"Unexpected artifact format: {artifact.name}")
            print(f"Verified Android package settings and compiled registration copy: {artifact.name}")
        if args.mode == "production":
            check_live(host, args.oidc_issuer)
            print(f"Verified public DNS, trusted TLS, readiness and discovery: {host}")
    except subprocess.CalledProcessError as exc:
        parser.exit(1, f"Android package tool failed: {exc}\n{exc.output[-4000:]}\n")
    except (ValueError, OSError) as exc:
        parser.exit(1, f"Android verification failed: {exc}\n")


if __name__ == "__main__":
    main()
