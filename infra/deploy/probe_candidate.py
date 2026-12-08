"""Verify the candidate through Docker networking before opening the public proxy."""

import json
import sys
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, Request, build_opener


def main(origin: str) -> None:
    http = build_opener(ProxyHandler({}))
    for path in ("/api/v1/privacy", "/api/v1/account-deletion"):
        with http.open("http://api:8000" + path, timeout=10) as response:
            if response.status != 200:
                sys.exit("A public information page is unavailable on the candidate.")
    issuer = origin + "/realms/kalorie"
    host = urlsplit(origin).netloc
    for name in ("/.well-known/openid-configuration", "/protocol/openid-connect/certs"):
        request = Request(
            "http://keycloak:8080/realms/kalorie" + name,
            headers={"X-Forwarded-Proto": "https", "X-Forwarded-Host": host},
        )
        with http.open(request, timeout=10) as response:
            payload = json.load(response)
        if name.startswith("/.well-known"):
            if payload["issuer"] != issuer or payload["jwks_uri"] != issuer + "/protocol/openid-connect/certs":
                sys.exit("The private Keycloak candidate exposes a different issuer.")
        elif not any(key.get("alg") == "RS256" for key in payload["keys"]):
            sys.exit("The private Keycloak candidate lacks its RSA signing key.")


if __name__ == "__main__":
    main(sys.argv[1])
