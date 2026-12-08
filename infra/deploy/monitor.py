"""Check external HTTPS, issuer, certificate lifetime and Linux disk space."""

import argparse
import json
import math
import re
import shutil
import socket
import ssl
import sys
from time import time
from urllib.request import urlopen


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--public-host")
    parser.add_argument("--disk", action="append", default=[])
    parser.add_argument("--min-free-gib", type=float, default=5)
    parser.add_argument("--min-cert-days", type=float, default=14)
    parser.add_argument("--ca-file")
    args = parser.parse_args()
    if not args.public_host and not args.disk:
        parser.error("Provide --public-host or at least one --disk.")
    if not all(math.isfinite(value) and value >= 0 for value in (args.min_free_gib, args.min_cert_days)):
        parser.error("Thresholds must be nonnegative.")

    report = {"disk_free_gib": {}, "problems": []}
    problems = report["problems"]
    for path in args.disk:
        try:
            free_gib = shutil.disk_usage(path).free / (1024**3)
            report["disk_free_gib"][path] = round(free_gib, 2)
            if free_gib < args.min_free_gib:
                problems.append(f"Disk free space below the threshold at {path}.")
        except OSError:
            problems.append(f"Cannot measure free disk space at {path}.")

    if args.public_host:
        host = args.public_host
        if not re.fullmatch(r"(?:[a-z0-9][a-z0-9-]*\.)+[a-z][a-z0-9-]+", host):
            parser.error("Use a DNS hostname without protocol, port or path.")
        context = ssl.create_default_context(cafile=args.ca_file)
        try:
            with socket.create_connection((host, 443), timeout=10) as transport:
                with context.wrap_socket(transport, server_hostname=host) as connection:
                    expires = ssl.cert_time_to_seconds(connection.getpeercert()["notAfter"])
            remaining_days = (expires - time()) / 86400
            report["certificate_days_remaining"] = round(remaining_days, 2)
            if remaining_days < args.min_cert_days:
                problems.append("TLS certificate renewal deadline is approaching.")
        except (OSError, KeyError, ValueError):
            problems.append("Cannot verify the TLS certificate.")

        origin = f"https://{host}"
        issuer = origin + "/realms/kalorie"
        checks = (
            (origin + "/health/live", "status", "ok"),
            (origin + "/health/ready", "status", "ok"),
            (issuer + "/.well-known/openid-configuration", "issuer", issuer),
        )
        for endpoint, key, expected in checks:
            try:
                with urlopen(endpoint, context=context, timeout=10) as response:
                    payload = json.load(response)
                    valid = response.geturl() == endpoint and isinstance(payload, dict) and payload.get(key) == expected
                if not valid:
                    problems.append(f"Unexpected response from {endpoint}.")
            except (OSError, ValueError):
                problems.append(f"Cannot verify {endpoint}.")

    print(json.dumps(report, ensure_ascii=False))
    if problems:
        sys.exit(1)


if __name__ == "__main__":
    main()
