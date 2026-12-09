"""Verify registration, resend and password reset with a dedicated mailbox."""

import argparse
import getpass
import html.parser
import json
import re
import secrets
import ssl
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import warnings

from check_native_auth import PLAY_CALLBACK, Auth, NoRedirect, claims
from configure_smtp import ADDRESS, CheckError, check_smtp_settings, require

REALM_PATH = "/realms/kalorie"


def origin_for(issuer):
    parts = urllib.parse.urlsplit(issuer)
    require(
        parts.scheme == "https"
        and parts.hostname
        and parts.username is None
        and parts.path == REALM_PATH
        and not parts.query
        and not parts.fragment,
        "Issuer must be the exact HTTPS URL ending in /realms/kalorie.",
    )
    return f"https://{parts.netloc}"


def checked_action(issuer, action, endpoint):
    parts = urllib.parse.urlsplit(action)
    require(
        f"{parts.scheme}://{parts.netloc}" == origin_for(issuer)
        and parts.path == f"{REALM_PATH}/login-actions/{endpoint}"
        and not parts.fragment,
        "Keycloak action points outside the configured HTTPS issuer or to an unexpected page.",
    )
    return action


def reset_link(issuer, url):
    checked_action(issuer, url, "action-token")
    keys = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query).get("key")
    require(
        keys and len(keys) == 1,
        "The reset link must contain one Keycloak action token.",
    )
    return url


class ResetPage(html.parser.HTMLParser):
    def __init__(self):
        super().__init__()
        self.forgot = None
        self.reset = None
        self.update = None

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "a" and "/login-actions/reset-credentials?" in attrs.get("href", ""):
            self.forgot = attrs["href"]
        if tag == "form" and attrs.get("id") == "kc-reset-password-form":
            self.reset = attrs.get("action")
        if tag == "form" and attrs.get("id") == "kc-passwd-update-form":
            self.update = attrs.get("action")


def reset_page(response, message):
    require(isinstance(response, tuple) and response[:2] == (200, "text/html"), message)
    page = ResetPage()
    page.feed(response[2].decode())
    return page


def inspect_smtp(issuer, context, token):
    request = urllib.request.Request(
        origin_for(issuer) + "/admin/realms/kalorie",
        headers={"Authorization": f"Bearer {token}", "Accept": "application/json"},
    )
    opener = urllib.request.build_opener(
        NoRedirect(),
        urllib.request.ProxyHandler({}),
        urllib.request.HTTPSHandler(context=context),
    )
    with opener.open(request, timeout=30) as response:
        check_smtp_settings(json.load(response))


def exercise(issuer, context, address, receive_code, receive_link, *, wait=time.sleep):
    username = "mail-check-" + secrets.token_hex(7)
    password = "Racje-mail-" + secrets.token_urlsafe(24)
    replacement = "Racje-reset-" + secrets.token_urlsafe(24)

    def new_auth():
        return Auth(issuer, context, callback=PLAY_CALLBACK)

    def identity(auth, callback):
        require(
            isinstance(callback, str), "Keycloak did not complete the authorization."
        )
        status, tokens = auth.tokens(callback)
        require(
            status == 200 and "id_token" in tokens,
            "Keycloak did not issue an ID token.",
        )
        result = claims(tokens["id_token"])
        require(
            result.get("nonce") == auth.nonce
            and result.get("email_verified") is True
            and result.get("email") == address
            and result.get("preferred_username") == username
            and result.get("sub"),
            "The ID token does not describe the verified test account.",
        )
        return result["sub"]

    def check_code(code):
        require(
            re.fullmatch(r"[0-9]{8}", code),
            "Enter the 8-digit registration code from the message.",
        )
        return code

    def pending_code(response):
        require(
            isinstance(response, dict),
            "Registration did not return a Keycloak challenge.",
        )
        require(
            response.get("error") != "mail_unavailable",
            "Keycloak reported mail_unavailable. Check SMTP.",
        )
        require(
            response.get("step") == "email_code" and not response.get("error"),
            "Keycloak did not accept the request for a registration code.",
        )
        return response

    print("Requesting first registration email.", flush=True)
    registration = new_auth()
    registration_start = registration.start("registrations")
    require(
        isinstance(registration_start, dict)
        and registration_start.get("step") == "email",
        "The Calorie registration flow did not start.",
    )
    pending = pending_code(
        registration.request(registration_start["action"], {"email": address})
    )
    resend_after = time.monotonic() + 61
    cooldown = registration.request(pending["action"], {"email": address})
    require(
        isinstance(cooldown, dict)
        and cooldown.get("step") == "email_code"
        and cooldown.get("error") == "mail_wait",
        "Immediate resend did not return mail_wait.",
    )
    first_code = check_code(receive_code("first"))
    print("First email received. Waiting for the resend window.", flush=True)
    wait(max(0, resend_after - time.monotonic()))
    pending = pending_code(registration.request(cooldown["action"], {"email": address}))
    new_code = check_code(receive_code("resent"))
    require(
        new_code != first_code,
        "The resent message supplied the same code. Check the newest message.",
    )
    rejected = registration.request(pending["action"], {"code": first_code})
    require(
        isinstance(rejected, dict)
        and rejected.get("step") == "email_code"
        and rejected.get("error") == "code_invalid",
        "The first code was not rejected after resend.",
    )
    form = registration.request(rejected["action"], {"code": new_code})
    require(
        isinstance(form, dict)
        and form.get("step") == "register"
        and form.get("email") == address,
        "The resent code did not verify the mailbox.",
    )
    callback = registration.request(
        form["action"],
        {
            "email": address,
            "username": username,
            "password": password,
            "password-confirm": password,
        },
    )
    subject = identity(registration, callback)
    print(
        "PASS Both registration emails received, cooldown enforced and earlier code rejected.",
        flush=True,
    )

    print("Requesting password reset from the Keycloak browser login.", flush=True)
    reset = new_auth()
    login = reset_page(
        reset.start("auth", native=False), "The Keycloak login page is unavailable."
    )
    require(login.forgot, "The Keycloak login page has no password reset link.")
    reset_start = checked_action(
        issuer, urllib.parse.urljoin(issuer, login.forgot), "reset-credentials"
    )
    form = reset_page(
        reset.request(reset_start, native=False), "Password reset did not open."
    )
    require(form.reset, "The password reset form is missing.")
    action = checked_action(issuer, form.reset, "reset-credentials")
    reset_page(
        reset.request(action, {"username": address}, native=False),
        "Keycloak did not accept the password reset request.",
    )
    url = reset_link(issuer, receive_link())
    # Open from a fresh cookie jar, as when the message is viewed on another device.
    mail_browser = new_auth()
    update = reset_page(
        mail_browser.request(url, native=False),
        "The reset link did not open the password form.",
    )
    require(update.update, "The reset link did not present a password update form.")
    action = checked_action(issuer, update.update, "required-action")
    mail_browser.request(
        action,
        {"password-new": replacement, "password-confirm": replacement},
        native=False,
    )

    def sign_in(value):
        auth = new_auth()
        prompt = auth.start("auth")
        require(
            isinstance(prompt, dict) and prompt.get("step") == "login",
            "The native login form is missing.",
        )
        response = auth.request(
            prompt["action"], {"username": address, "password": value}
        )
        return auth, response

    current, callback = sign_in(replacement)
    require(
        identity(current, callback) == subject,
        "The new password opened a different Keycloak account.",
    )
    _, previous = sign_in(password)
    require(
        isinstance(previous, dict)
        and previous.get("step") == "login"
        and previous.get("error") == "retry",
        "The previous password was not rejected.",
    )
    replay = new_auth().request(url, native=False)
    if isinstance(replay, tuple) and replay[0] == 200:
        require(
            not reset_page(replay, "Unexpected reset result.").update,
            "The reset link is still usable.",
        )
    else:
        require(
            isinstance(replay, tuple) and replay[0] in (400, 401, 403, 410),
            "Could not confirm rejection of the used reset link.",
        )
    print(
        "PASS Reset email received, link used once, new password accepted and previous password rejected."
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--issuer", required=True, help="Exact HTTPS issuer ending in /realms/kalorie"
    )
    parser.add_argument("--ca-file", help="CA certificate for an isolated test realm")
    operation = parser.add_mutually_exclusive_group(required=True)
    operation.add_argument(
        "--inspect-smtp",
        action="store_true",
        help="Read realm SMTP settings without sending mail",
    )
    operation.add_argument(
        "--send-test-mail",
        action="store_true",
        help="Create one disposable account and send three emails",
    )
    args = parser.parse_args()
    require(__debug__, "Run Python without -O.")
    require(
        sys.stdin.isatty(),
        "Run in an interactive terminal so credentials and links can be entered privately.",
    )
    origin_for(args.issuer)
    context = ssl.create_default_context(cafile=args.ca_file)
    with warnings.catch_warnings():
        warnings.simplefilter("error", getpass.GetPassWarning)
        if args.inspect_smtp:
            token = getpass.getpass(
                "Short-lived Keycloak Admin API access token: "
            ).strip()
            require(token, "Provide the access token.")
            inspect_smtp(args.issuer, context, token)
            print(
                "PASS Realm SMTP settings meet the release requirements. Delivery check is separate."
            )
            return

        address = (
            getpass.getpass("New dedicated test mailbox address: ").strip().lower()
        )
        require(
            len(address) <= 254 and ADDRESS.fullmatch(address),
            "Provide a valid mailbox address.",
        )
        require(
            input(
                "Type SEND to confirm this unused mailbox is owned by you and dedicated to this test: "
            )
            == "SEND",
            "Test cancelled before contacting Keycloak.",
        )
        exercise(
            args.issuer,
            context,
            address,
            lambda stage: getpass.getpass(
                f"Code from the {stage} registration email: "
            ).strip(),
            lambda: getpass.getpass(
                "Copy the original reset link from the message and paste it here: "
            ).strip(),
        )


if __name__ == "__main__":
    try:
        main()
    except CheckError as error:
        sys.exit(f"FAIL {error}")
    except urllib.error.HTTPError as error:
        sys.exit(f"FAIL Keycloak returned HTTP {error.code}.")
    except (urllib.error.URLError, OSError):
        sys.exit(
            "FAIL Connection failed. Check HTTPS reachability, certificate trust and timeouts."
        )
    except getpass.GetPassWarning:
        sys.exit("FAIL This terminal cannot hide input.")
    except (AssertionError, KeyError, TypeError, ValueError):
        sys.exit(
            "FAIL Unexpected Keycloak response. Check the issuer and installed Calorie provider."
        )
    except (KeyboardInterrupt, EOFError):
        sys.exit("FAIL Test interrupted.")
