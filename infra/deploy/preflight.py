"""Verify the resolved public deployment environment without printing secrets."""

import json
import re
import sys


def main() -> None:
    services = json.load(sys.stdin)["services"]
    api = services["api"]["environment"]
    identity = services["keycloak"]["environment"]
    email = r"[^\s@<>]+@[^\s@<>]+\.[^\s@<>]+"
    if not re.fullmatch(email, api.get("PUBLIC_SUPPORT_EMAIL", "")):
        sys.exit("Set PUBLIC_SUPPORT_EMAIL to the real published support address.")
    operator = api.get("PUBLIC_OPERATOR_NAME", "")
    if not operator.strip() or len(operator) > 120 or not operator.isprintable():
        sys.exit("Set PUBLIC_OPERATOR_NAME to the name of the public app operator.")
    if not re.fullmatch(email, identity.get("CALORIE_SMTP_FROM", "")):
        sys.exit("Set CALORIE_SMTP_FROM to the verified SMTP sender address.")
    for key in ("CALORIE_SMTP_HOST", "CALORIE_SMTP_USER", "CALORIE_SMTP_PASSWORD"):
        if not identity.get(key, "").strip():
            sys.exit(f"Set {key} for public account mail.")
    starttls = identity.get("CALORIE_SMTP_STARTTLS") == "true"
    tls = identity.get("CALORIE_SMTP_SSL") == "true"
    if starttls == tls or identity.get("CALORIE_SMTP_AUTH") != "true":
        sys.exit("Enable SMTP authentication and exactly one of STARTTLS or implicit TLS.")
    port = identity.get("CALORIE_SMTP_PORT", "")
    if not port.isdecimal() or not 1 <= int(port) <= 65535:
        sys.exit("Set CALORIE_SMTP_PORT to the SMTP submission port.")
    print(api["AI_OPENAI_LIVE_ENABLED"])


if __name__ == "__main__":
    main()
