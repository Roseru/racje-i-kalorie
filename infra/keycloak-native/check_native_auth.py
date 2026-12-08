"""Exercise registration and sign-in on an isolated Keycloak realm and Mailpit."""

import argparse
import base64
import hashlib
import html.parser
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
PLAY_CALLBACK = "pl.roseru.kalorie.play:/oauth2redirect"
AUTH_HEADER = {"X-Calorie-Native-Auth": "1"}
CLIENT = "calorie-android"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class LoginForm(html.parser.HTMLParser):
    def __init__(self):
        super().__init__()
        self.action = None

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if tag == "form" and values.get("id") == "kc-form-login":
            self.action = values["action"]


def unpadded(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


class Auth:
    def __init__(self, issuer, context, *, callback=CALLBACK):
        self.issuer = issuer
        self.issuer_parts = urllib.parse.urlsplit(issuer)
        self.callback = callback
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
                response = self.client.open(urllib.request.Request(url, data=data, headers=headers), timeout=60)
            except urllib.error.HTTPError as error:
                response = error
            with response:
                if 300 <= response.status < 400:
                    location = response.headers["Location"]
                    if location.startswith(self.callback + "?"):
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
                "redirect_uri": self.callback,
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
                "redirect_uri": self.callback,
                "code": params["code"][0],
                "code_verifier": verifier or self.verifier,
            },
            native=False,
        )
        assert content_type == "application/json"
        return status, json.loads(body)


def email_code(mailpit, address, *, previous=None):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for _ in range(20):
        with opener.open(mailpit + "/api/v1/messages", timeout=5) as response:
            messages = json.load(response)["messages"]
        for message in messages:
            if any(recipient["Address"] == address for recipient in message["To"]):
                with opener.open(mailpit + "/api/v1/message/" + message["ID"], timeout=5) as response:
                    text = json.load(response)["Text"]
                match = re.search(r"Twój kod rejestracji: ([0-9]{8})", text)
                if match and match.group(1) != previous:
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
    parser.add_argument("--wait-for-resend", action="store_true", help="Wait for the same-address resend cooldown")
    parser.add_argument("--wait-for-expiration", action="store_true", help="Wait for a genuine email code to expire")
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
    username = f"auth-check-{secrets.token_hex(5)}"
    address = f"{username}@example.test"
    password = "Racje-test-" + secrets.token_urlsafe(20)

    def new_auth(*, callback=CALLBACK):
        return Auth(issuer, context, callback=callback)

    def start_registration(registration, address):
        first = registration.start("registrations")
        assert first["step"] == "email"
        pending = registration.request(first["action"], {"email": address})
        assert pending["step"] == "email_code"
        return pending

    def require_proven_address(registration, pending, address, code):
        form = registration.request(pending["action"], {"code": code})
        assert form["step"] == "register" and form["email"] == address
        return form

    registration = new_auth()
    pending = start_registration(registration, address)
    code = email_code(mailpit, address)
    wait = registration.request(pending["action"], {"email": address})
    assert wait["step"] == "email_code" and wait["error"] == "mail_wait"
    wrong_code = f"{(int(code) + 1) % 100_000_000:08d}"
    rejected = registration.request(wait["action"], {"code": wrong_code})
    assert rejected["step"] == "email_code" and rejected["error"] == "code_invalid"
    before_verification = new_auth()
    prompt = before_verification.start("auth")
    rejected_login = before_verification.request(prompt["action"], {"username": address, "password": password})
    assert rejected_login["step"] == "login"
    form = require_proven_address(registration, rejected, address, code)
    fields = {"email": address, "username": f" {username.upper()} ", "password": password, "password-confirm": password}
    profile = registration.request(form["action"], {**fields, "email": "other@example.test"})
    assert profile["step"] == "register" and profile["error"] == "retry"
    old_fields = {key: value for key, value in fields.items() if key != "username"}
    legacy = registration.request(profile["action"], {**old_fields, "firstName": "Próba", "lastName": "Starsza"})
    assert legacy["step"] == "register" and legacy["error"] == "username_invalid"
    invalid_name = registration.request(legacy["action"], {**fields, "username": "bad@example.test"})
    assert invalid_name["step"] == "register" and invalid_name["error"] == "username_invalid"
    invalid_password = registration.request(invalid_name["action"], {**fields, "password-confirm": "different"})
    assert invalid_password["step"] == "register" and invalid_password["error"] == "password_invalid"
    callback = registration.request(invalid_password["action"], fields)
    status, tokens = registration.tokens(callback)
    assert status == 200 and tokens["refresh_token"]
    identity = claims(tokens["id_token"])
    access = claims(tokens["access_token"])
    assert identity["nonce"] == registration.nonce and identity["email_verified"] is True
    assert identity["preferred_username"] == username
    assert not identity.get("given_name") and not identity.get("family_name")
    assert identity["sub"] == access["sub"]
    assert "calorie-api" in access["aud"]
    assert set(access["resource_access"]["calorie-api"]["roles"]) == {"user"}
    assert registration.tokens(callback)[0] == 400
    print("PASS registration without names, verified email binding, invalid fields, cooldown and one-use authorization code")

    duplicate_name = new_auth()
    second_address = f"other-{address}"
    pending = start_registration(duplicate_name, second_address)
    form = require_proven_address(duplicate_name, pending, second_address, email_code(mailpit, second_address))
    collision = duplicate_name.request(form["action"], {**fields, "email": second_address})
    assert collision["step"] == "register" and collision["error"] == "username_taken"
    print("PASS case-insensitive username uniqueness after email proof")

    login = new_auth()
    prompt = login.start("auth")
    assert prompt["step"] == "login"
    retry = login.request(prompt["action"], {"username": address, "password": "invalid"})
    assert retry["step"] == "login" and retry["error"] == "retry"
    callback = login.request(retry["action"], {"username": address, "password": password})
    assert login.tokens(callback, verifier=secrets.token_urlsafe(48))[0] == 400

    second_login = new_auth()
    prompt = second_login.start("auth")
    callback = second_login.request(prompt["action"], {"username": username, "password": password})
    status, tokens = second_login.tokens(callback)
    assert status == 200 and claims(tokens["id_token"])["sub"] == identity["sub"]
    email_login = new_auth()
    prompt = email_login.start("auth")
    callback = email_login.request(prompt["action"], {"username": address, "password": password})
    status, tokens = email_login.tokens(callback)
    assert status == 200 and claims(tokens["id_token"])["sub"] == identity["sub"]

    browser = new_auth()
    status, content_type, page = browser.start("auth", native=False)
    assert status == 200 and content_type == "text/html"
    login_form = LoginForm()
    login_form.feed(page.decode())
    assert login_form.action
    callback = browser.request(login_form.action, {"username": username, "password": password}, native=False)
    status, tokens = browser.tokens(callback)
    assert status == 200 and claims(tokens["id_token"])["sub"] == identity["sub"]
    print("PASS same subject for username, email and browser login, invalid password, PKCE verifier rejection")

    play = new_auth(callback=PLAY_CALLBACK)
    prompt = play.start("auth")
    callback = play.request(prompt["action"], {"username": username, "password": password})
    status, tokens = play.tokens(callback)
    assert status == 200 and claims(tokens["id_token"])["sub"] == identity["sub"]
    print("PASS exact Play and legacy callback URIs with PKCE")

    if args.wait_for_resend:
        resend = new_auth()
        resend_address = f"resend-{address}"
        pending = start_registration(resend, resend_address)
        old_code = email_code(mailpit, resend_address)
        time.sleep(61)
        pending = resend.request(pending["action"], {"email": resend_address})
        assert pending["step"] == "email_code" and "error" not in pending
        rejected = resend.request(pending["action"], {"code": old_code})
        assert rejected["step"] == "email_code" and rejected["error"] == "code_invalid"
        renewed_code = email_code(mailpit, resend_address, previous=old_code)
        require_proven_address(resend, rejected, resend_address, renewed_code)
        print("PASS same-address resend and invalidation of the earlier code")

        duplicate_email = new_auth()
        pending = start_registration(duplicate_email, address)
        form = require_proven_address(duplicate_email, pending, address, email_code(mailpit, address, previous=code))
        collision = duplicate_email.request(form["action"], {**fields, "username": f"other-{username}"})
        assert collision["step"] == "register" and collision["error"] == "already_registered"
        print("PASS email uniqueness after proving mailbox possession")

    if args.wait_for_expiration:
        expiring = new_auth()
        expiring_address = f"expiring-{address}"
        pending = start_registration(expiring, expiring_address)
        expiring_code = email_code(mailpit, expiring_address)
        time.sleep(301)
        expired = expiring.request(pending["action"], {"code": expiring_code})
        assert expired["step"] == "email" and expired["error"] == "code_expired"
        renewed = expiring.request(expired["action"], {"email": expiring_address})
        assert renewed["step"] == "email_code"
        renewed_code = email_code(mailpit, expiring_address, previous=expiring_code)
        require_proven_address(expiring, renewed, expiring_address, renewed_code)
        print("PASS expired email code is rejected and a fresh code can be issued")


if __name__ == "__main__":
    main()
