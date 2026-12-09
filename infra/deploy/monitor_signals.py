"""Check privacy-preserving SMTP delivery and AI queue signals from the operator host."""

import argparse
import json
import os
import re
import stat
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

BREVO_REPORT = "https://api.brevo.com/v3/smtp/statistics/aggregatedReport"
BREVO_FIELDS = (
    "requests",
    "delivered",
    "hardBounces",
    "softBounces",
    "blocked",
    "invalid",
    "spamReports",
)
QUEUE_FIELDS = (
    "queued",
    "ready",
    "running",
    "expired_leases",
    "past_deadline",
    "oldest_ready_seconds",
)
REGISTRATION_LOG = re.compile(r"\bCALORIE_SMTP_REGISTRATION_SEND_FAILED\s*$")
RESET_LOG = re.compile(
    r'\btype="SEND_RESET_PASSWORD_ERROR"[^\r\n]*?\brealmName="kalorie"[^\r\n]*?\berror="email_send_failed"'
)


class SignalError(Exception):
    """A diagnostic safe to include in a scheduled report."""


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def read_key(path):
    info = path.lstat()
    if (
        not stat.S_ISREG(info.st_mode)
        or info.st_uid != os.getuid()
        or stat.S_IMODE(info.st_mode) != 0o600
    ):
        raise SignalError(
            "The Brevo API key must be in a regular owner-only file with mode 600."
        )
    key = path.read_text().strip()
    if not key or any(not 33 <= ord(char) <= 126 for char in key):
        raise SignalError("The Brevo API key file must contain one key.")
    return key


def counters(data, fields):
    if not isinstance(data, dict):
        raise SignalError("The signal did not provide the expected aggregate.")
    result = {field: data.get(field) for field in fields}
    if any(type(value) is not int or value < 0 for value in result.values()):
        raise SignalError("The signal did not provide complete nonnegative counters.")
    return result


def brevo_stats(key, days, *, opener=None):
    opener = opener or urllib.request.build_opener(
        NoRedirect(), urllib.request.ProxyHandler({})
    )
    request = urllib.request.Request(
        BREVO_REPORT + f"?days={days}",
        headers={"api-key": key, "Accept": "application/json"},
    )
    with opener.open(request, timeout=15) as response:
        return counters(json.load(response), BREVO_FIELDS)


def brevo_problems(counts, failure_limit):
    failures = sum(
        counts[field] for field in ("hardBounces", "softBounces", "blocked", "invalid")
    )
    problems = []
    if failures >= failure_limit:
        problems.append("Brevo bounce, block or invalid-address threshold reached.")
    if counts["spamReports"]:
        problems.append("Brevo reported a spam complaint.")
    return problems


def queue_problems(counts, enabled, worker_running, *, max_ready, max_wait_seconds):
    problems = []
    if not enabled:
        return problems
    if not worker_running:
        problems.append(
            "The deployed API enables live AI but the worker is not running."
        )
    if (
        counts["ready"] >= max_ready
        or counts["oldest_ready_seconds"] >= max_wait_seconds
    ):
        problems.append("The AI queue backlog threshold was reached.")
    if counts["expired_leases"] or counts["past_deadline"]:
        problems.append("At least one AI job has an expired lease or deadline.")
    return problems


def smtp_log_counts(logs):
    registration = reset = 0
    for line in logs.splitlines():
        registration += bool(REGISTRATION_LOG.search(line))
        reset += bool(RESET_LOG.search(line))
    return {"registration_failures": registration, "reset_failures": reset}


def local_signals(args):
    base = Path(__file__).resolve().parent
    command = [
        "docker",
        "compose",
        "--env-file",
        str(args.runtime_env.resolve(strict=True)),
        "--project-name",
        "calorie-public",
        "-f",
        str(base / "compose.yaml"),
        "--profile",
        "ai",
    ]
    environment = {
        **os.environ,
        "PUBLIC_HOST": args.public_host,
        "CALORIE_RELEASE": args.revision,
    }

    def run(*extra, source=None):
        process = subprocess.run(
            command + list(extra),
            check=False,
            env=environment,
            input=source,
            text=True,
            capture_output=True,
            timeout=25,
        )
        if process.returncode:
            raise SignalError("The local Compose signal could not be read.")
        return process.stdout

    services = set(run("ps", "--status", "running", "--services").splitlines())
    report = {"problems": []}
    try:
        source = (base / "read_ai_queue.py").read_text(encoding="utf-8")
        raw = json.loads(run("exec", "-T", "api", "python", "-", source=source))
        counts = counters(raw, QUEUE_FIELDS)
        if type(raw.get("enabled")) is not bool:
            raise SignalError("The deployed AI status is missing.")
        enabled, worker_running = raw["enabled"], "worker" in services
        report["ai_queue"] = {
            "enabled": enabled,
            "worker_running": worker_running,
            **counts,
        }
        report["problems"].extend(
            queue_problems(
                counts,
                enabled,
                worker_running,
                max_ready=args.max_ready,
                max_wait_seconds=args.max_wait_seconds,
            )
        )
    except (SignalError, OSError, ValueError, subprocess.SubprocessError):
        report["problems"].append("The aggregated AI queue could not be read.")
    try:
        if "keycloak" not in services:
            raise SignalError("Keycloak is not running.")
        logs = run("logs", "--no-color", "--no-log-prefix", "--since", "1h", "keycloak")
        counts = smtp_log_counts(logs)
        report["smtp_submission_last_hour"] = counts
        if sum(counts.values()):
            report["problems"].append("Keycloak recorded an SMTP submission failure.")
    except (SignalError, OSError, subprocess.SubprocessError):
        report["problems"].append(
            "Keycloak SMTP submission counters could not be read."
        )
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    checks = parser.add_subparsers(dest="check", required=True)
    local = checks.add_parser(
        "local", help="Check Keycloak SMTP submission and the worker queue on the VM"
    )
    local.add_argument("--runtime-env", type=Path, required=True)
    local.add_argument("--public-host", required=True)
    local.add_argument("--revision", required=True)
    local.add_argument("--max-ready", type=int, default=10)
    local.add_argument("--max-wait-seconds", type=int, default=120)
    provider = checks.add_parser(
        "brevo", help="Connect to the Brevo aggregate report with a local API key"
    )
    provider.add_argument("--key-file", type=Path, required=True)
    provider.add_argument("--days", type=int, choices=range(1, 8), default=2)
    provider.add_argument("--failure-limit", type=int, default=1)
    args = parser.parse_args()
    try:
        if args.check == "local":
            if not re.fullmatch(
                r"[a-z0-9][a-z0-9.-]{1,253}", args.public_host
            ) or not re.fullmatch(r"[0-9a-f]{40}", args.revision):
                parser.error("Use the deployed DNS hostname and full release SHA.")
            if min(args.max_ready, args.max_wait_seconds) < 1:
                parser.error("Queue thresholds must be positive.")
            report = local_signals(args)
        else:
            if args.failure_limit < 1:
                parser.error("The failure limit must be positive.")
            counts = brevo_stats(read_key(args.key_file), args.days)
            report = {
                "brevo": {"days_including_today": args.days, **counts},
                "problems": brevo_problems(counts, args.failure_limit),
            }
    except urllib.error.HTTPError as error:
        report = {"problems": [f"Brevo aggregate API returned HTTP {error.code}."]}
    except SignalError as error:
        report = {"problems": [str(error)]}
    except (OSError, ValueError, subprocess.SubprocessError):
        report = {"problems": ["Could not read the requested monitoring signal."]}
    print(json.dumps(report))
    sys.exit(bool(report["problems"]))


if __name__ == "__main__":
    main()
