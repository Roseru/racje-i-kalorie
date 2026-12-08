"""Exercise an isolated Keycloak realm and Mailpit without a browser."""

import argparse
import base64
import hashlib
import http.cookiejar
import json
import re
import secrets
import socket
import ssl
import time
import urllib.error
import urllib.parse
import urllib.request


MEDIA_TYPE = "application/vnd.calorie.auth+json"
CALLBACK = "pl.roseru.kalorie:/oauth2redirect"
AUTH_HEADER = {"X-Calorie-Native-Auth": "1"}
CLIENT = "calorie-android"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def unpadded(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


class Auth:
    def __init__(self, issuer, context):
        self.issuer = issuer
        self.issuer_parts = urllib.parse.urlsplit(issuer)
        self.client = urllib.request.build_opener(
            NoRedirect(),
            urllib.request.ProxyHandler({}),
            urllib.request.HTTPSHandler(context=context),
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()),
        )
        self.verifier = secrets.token_urlsafe(48)
        self.nonce = secrets.token_urlsafe(24)
        self.state = secrets.token_urlsafe(24)

    def request(self, url, fields=None, *, native=True):
        for _ in range(8):
            parts = urllib.parse.urlsplit(url)
            assert parts.scheme == self.issuer_parts.scheme
            assert parts.netloc == self.issuer_parts.netloc
            assert parts.path.startswith(self.issuer_parts.path + "/")
            data = urllib.parse.urlencode(fields).encode() if fields is not None else None
            headers = AUTH_HEADER if native else {}
            try:
                response = self.client.open(urllib.request.Request(url, data=data, headers=headers), timeout=15)
            except urllib.error.HTTPError as error:
                response = error
            with response:
                if 300 <= response.status < 400:
                    location = response.headers["Location"]
                    if location.startswith(CALLBACK + "?"):
                        return location
                    assert response.status in (302, 303) or fields is None
                    url = urllib.parse.urljoin(url, location)
                    fields = None
                elif native:
                    assert response.headers.get_content_type() == MEDIA_TYPE, (
                        f"Expected Keycloak challenge, got HTTP {response.status} "
                        f"{response.headers.get_content_type()}"
                    )
                    return json.load(response)
                else:
                    return response.status, response.headers.get_content_type(), response.read()
        raise AssertionError("Too many IdP redirects")

    def start(self, endpoint, *, native=True):
        query = urllib.parse.urlencode(
            {
                "client_id": CLIENT,
                "redirect_uri": CALLBACK,
                "response_type": "code",
                "scope": "openid profile",
                "prompt": "login",
                "state": self.state,
                "nonce": self.nonce,
                "code_challenge": unpadded(hashlib.sha256(self.verifier.encode()).digest()),
                "code_challenge_method": "S256",
            }
        )
        return self.request(self.issuer + "/protocol/openid-connect/" + endpoint + "?" + query, native=native)

    def tokens(self, callback, *, verifier=None):
        assert isinstance(callback, str), f"Expected callback, got {callback.get('step')} ({callback.get('error')})"
        params = urllib.parse.parse_qs(urllib.parse.urlsplit(callback).query)
        assert params["state"] == [self.state] and params["iss"] == [self.issuer]
        status, content_type, body = self.request(
            self.issuer + "/protocol/openid-connect/token",
            {
                "grant_type": "authorization_code",
                "client_id": CLIENT,
                "redirect_uri": CALLBACK,
                "code": params["code"][0],
                "code_verifier": verifier or self.verifier,
            },
            native=False,
        )
        assert content_type == "application/json"
        return status, json.loads(body)


def email_code(mailpit, address):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for _ in range(20):
        with opener.open(mailpit + "/api/v1/messages", timeout=5) as response:
            messages = json.load(response)["messages"]
        for message in messages:
            if any(recipient["Address"] == address for recipient in message["To"]):
                with opener.open(mailpit + "/api/v1/message/" + message["ID"], timeout=5) as response:
                    text = json.load(response)["Text"]
                match = re.search(r"Twój kod rejestracji: ([0-9]{8})", text)
                if match:
                    return match.group(1)
        time.sleep(0.5)
    raise AssertionError("Registration code did not arrive in Mailpit")


def claims(token):
    payload = token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--issuer", required=True, help="HTTPS issuer of an isolated kalorie realm")
    parser.add_argument("--mailpit", default="http://127.0.0.1:39080")
    parser.add_argument("--ca-file")
    parser.add_argument("--local-route", action="store_true", help="Reach the issuer's hostname through 127.0.0.1")
    args = parser.parse_args()
    issuer = args.issuer.rstrip("/")
    issuer_parts = urllib.parse.urlsplit(issuer)
    mailpit = args.mailpit.rstrip("/")
    assert issuer_parts.scheme == "https"
    assert urllib.parse.urlsplit(mailpit).hostname in ("127.0.0.1", "localhost")
    if args.local_route:
        getaddrinfo = socket.getaddrinfo

        def local_issuer(host, *pos, **kwargs):
            return getaddrinfo("127.0.0.1" if host == issuer_parts.hostname else host, *pos, **kwargs)

        socket.getaddrinfo = local_issuer
    context = ssl.create_default_context(cafile=args.ca_file)
    address = f"auth-check-{secrets.token_hex(5)}@example.test"
    password = "Racje-test-" + secrets.token_urlsafe(20)

    def new_auth():
        return Auth(issuer, context)

    registration = new_auth()
    first = registration.start("registrations")
    assert first["step"] == "email"
    pending = registration.request(first["action"], {"email": address})
    assert pending["step"] == "email_code"
    code = email_code(mailpit, address)
    wrong_code = f"{(int(code) + 1) % 100_000_000:08d}"
    rejected = registration.request(pending["action"], {"code": wrong_code})
    assert rejected["step"] == "email_code" and rejected["error"] == "code_invalid"
    before_verification = new_auth()
    prompt = before_verification.start("auth")
    rejected_login = before_verification.request(prompt["action"], {"username": address, "password": password})
    assert rejected_login["step"] == "login"
    form = registration.request(rejected["action"], {"code": code})
    assert form["step"] == "register" and form["email"] == address
    callback = registration.request(
        form["action"],
        {
            "email": address,
            "firstName": "Próba",
            "lastName": "Rejestracji",
            "password": password,
            "password-confirm": password,
        },
    )
    status, tokens = registration.tokens(callback)
    assert status == 200 and tokens["refresh_token"]
    identity = claims(tokens["id_token"])
    access = claims(tokens["access_token"])
    assert identity["nonce"] == registration.nonce and identity["email_verified"] is True
    assert identity["sub"] == access["sub"]
    assert "calorie-api" in access["aud"]
    assert set(access["resource_access"]["calorie-api"]["roles"]) == {"user"}
    assert registration.tokens(callback)[0] == 400
    print("PASS registration, incorrect email code, verified email and one-use authorization code")

    login = new_auth()
    prompt = login.start("auth")
    assert prompt["step"] == "login"
    retry = login.request(prompt["action"], {"username": address, "password": "invalid"})
    assert retry["step"] == "login" and retry["error"] == "retry"
    callback = login.request(retry["action"], {"username": address, "password": password})
    assert login.tokens(callback, verifier=secrets.token_urlsafe(48))[0] == 400

    second_login = new_auth()
    prompt = second_login.start("auth")
    callback = second_login.request(prompt["action"], {"username": address, "password": password})
    status, tokens = second_login.tokens(callback)
    assert status == 200 and claims(tokens["id_token"])["sub"] == identity["sub"]
    status, content_type, _ = new_auth().start("auth", native=False)
    assert status == 200 and content_type == "text/html"
    print("PASS native password login, invalid password, PKCE verifier rejection and browser fallback")


if __name__ == "__main__":
    main()
