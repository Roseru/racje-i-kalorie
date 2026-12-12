"""Reconcile the kalorie realm with deployment SMTP settings over the private Admin API."""

import argparse
import os
import re
import urllib.error

from migrate_username import private_admin

ADDRESS = re.compile(r"[^\s@<>]+@[^\s@<>]+\.[^\s@<>]+")
SMTP_ENVIRONMENT = {
    "host": "HOST",
    "port": "PORT",
    "from": "FROM",
    "auth": "AUTH",
    "user": "USER",
    "password": "PASSWORD",
    "starttls": "STARTTLS",
    "ssl": "SSL",
}


class CheckError(Exception):
    """A diagnostic safe to print without request data or credentials."""


def require(condition, message):
    if not condition:
        raise CheckError(message)


def validate_smtp(settings):
    for field in ("host", "port", "from", "user", "password"):
        value = settings.get(field, "")
        require(
            isinstance(value, str)
            and value.strip()
            and not re.fullmatch(r"\$\{[^{}]+\}", value.strip()),
            f"Realm SMTP setting {field} is absent or contains an unresolved placeholder.",
        )
    port = settings["port"]
    require(
        re.fullmatch(r"[0-9]{1,5}", port) and 1 <= int(port) <= 65535,
        "Invalid SMTP port.",
    )
    require(ADDRESS.fullmatch(settings["from"]), "Invalid SMTP sender address.")
    require(
        settings.get("auth") == "true",
        "The release configuration requires SMTP authentication.",
    )
    require(
        settings.get("authType", "basic") == "basic",
        "The CALORIE_SMTP_* release configuration uses username/password SMTP authentication.",
    )
    require(
        settings.get("debug", "false") == "false",
        "Disable SMTP debug logging for the release.",
    )
    transport = (settings.get("starttls", "false"), settings.get("ssl", "false"))
    require(
        transport in (("true", "false"), ("false", "true")),
        "Enable exactly one SMTP encryption mode, STARTTLS or implicit TLS.",
    )


def read_environment(environment):
    desired = {
        field: environment.get("CALORIE_SMTP_" + suffix, "")
        for field, suffix in SMTP_ENVIRONMENT.items()
    }
    # Keycloak interprets the masked representation as a request to retain the old password.
    require(
        desired["password"] != "**********",
        "Provide the actual SMTP password instead of its mask.",
    )
    validate_smtp(desired)
    return {**desired, "authType": "basic", "debug": "false"}


def check_realm(realm):
    require(
        realm.get("realm") == "kalorie", "The Admin API returned a different realm."
    )
    require(
        realm.get("enabled") is True
        and realm.get("registrationAllowed") is True
        and realm.get("resetPasswordAllowed") is True
        and realm.get("registrationFlow") == "calorie-email-proof-v1",
        "Enable the realm, Calorie registration flow and password reset.",
    )


def check_smtp_settings(realm):
    check_realm(realm)
    validate_smtp(realm.get("smtpServer") or {})


def configure(admin, desired, *, apply):
    realm = admin("kalorie")
    check_realm(realm)
    current = realm.get("smtpServer") or {}
    visible = {key: value for key, value in desired.items() if key != "password"}
    if not apply:
        differs = any(current.get(key) != value for key, value in visible.items())
        message = (
            "Realm SMTP fields differ from the deployment."
            if differs
            else "Realm SMTP fields match the deployment."
        )
        print(message + " Password values cannot be compared through the Admin API.")
        return
    # Replay the same values safely on every deploy. The REST representation masks the
    # existing password, so a no-op based only on visible fields would skip credential rotations.
    admin("kalorie", {"smtpServer": {**current, **desired}})
    updated = admin("kalorie")
    check_smtp_settings(updated)
    require(
        all(updated["smtpServer"].get(key) == value for key, value in visible.items()),
        "The saved realm SMTP settings differ from the deployment.",
    )
    print("Realm SMTP settings applied and verified through the private Admin API.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--private-keycloak",
        action="store_true",
        required=True,
        help="Use the private Compose service",
    )
    parser.add_argument(
        "--apply",
        action="store_true",
        help="Persist deployment values. Omit for read-only comparison.",
    )
    args = parser.parse_args()
    try:
        desired = read_environment(os.environ)
        configure(private_admin(), desired, apply=args.apply)
    except CheckError as error:
        parser.exit(1, f"Could not configure realm SMTP: {error}\n")
    except urllib.error.HTTPError as error:
        parser.exit(1, f"Keycloak Admin API returned HTTP {error.code}.\n")
    except (OSError, KeyError, TypeError, ValueError):
        parser.exit(
            1,
            "Could not read the private Keycloak Admin API. Check server readiness and migration credentials.\n",
        )


if __name__ == "__main__":
    main()
