"""Migrate the kalorie realm and assign usernames to verified legacy accounts."""

import argparse
import getpass
import json
import os
import re
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid


USERNAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{2,31}")
CALLBACKS = ("pl.roseru.kalorie:/oauth2redirect", "pl.roseru.kalorie.play:/oauth2redirect")
REGISTER_PASSWORD = "always_set_password_on_register_form"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def realm_state(admin):
    realm = admin("kalorie")
    if (
        realm.get("realm") != "kalorie"
        or realm.get("registrationFlow") != "calorie-email-proof-v1"
        or realm.get("loginWithEmailAllowed") is not True
        or realm.get("duplicateEmailsAllowed") is not False
        or not isinstance(realm.get("registrationEmailAsUsername"), bool)
    ):
        raise ValueError("The realm must use the Calorie flow with unique, login-enabled email addresses.")
    return realm


def migration_state(admin):
    realm = realm_state(admin)
    profile = admin("kalorie/users/profile")
    names = {
        field["name"]: field
        for field in profile["attributes"]
        if field["name"] in ("firstName", "lastName")
    }
    if names.keys() != {"firstName", "lastName"}:
        raise ValueError("The configured profile must contain firstName and lastName.")
    required_names = [field for field in names.values() if field.get("required") is not None]
    return realm["registrationEmailAsUsername"], profile, required_names


def android_client_state(admin):
    clients = [
        client for client in admin("kalorie/clients?clientId=calorie-android")
        if client.get("clientId") == "calorie-android"
    ]
    if len(clients) != 1 or not clients[0].get("id"):
        raise ValueError("The realm must have exactly one calorie-android client.")
    client = clients[0]
    client_path = "kalorie/clients/" + urllib.parse.quote(client["id"], safe="")
    redirects = admin(client_path)["redirectUris"]
    missing_callbacks = [callback for callback in CALLBACKS if callback not in redirects]
    return client_path, redirects, missing_callbacks


def registration_password_state(admin):
    executions = [
        execution for execution in admin("kalorie/authentication/flows/calorie-email-proof-v1/executions")
        if execution.get("providerId") == "registration-password-action"
    ]
    if len(executions) != 1 or executions[0].get("requirement") != "REQUIRED":
        raise ValueError("The Calorie registration flow must have a required password action.")
    execution = executions[0]
    config_id = execution.get("authenticationConfig")
    if config_id:
        path = "kalorie/authentication/config/" + urllib.parse.quote(config_id, safe="")
        settings = admin(path)
        return path, "PUT", settings, (settings.get("config") or {}).get(REGISTER_PASSWORD) != "true"
    execution_id = urllib.parse.quote(execution["id"], safe="")
    path = f"kalorie/authentication/executions/{execution_id}/config"
    return path, "POST", {"alias": f"calorie-password-after-email-proof-{execution_id}", "config": {}}, True


def migrate(admin, *, apply):
    email_as_username, profile, required_names = migration_state(admin)
    client_path, redirects, missing_callbacks = android_client_state(admin)
    password_path, password_method, password_settings, password_changed = registration_password_state(admin)
    if not (required_names or email_as_username or missing_callbacks or password_changed):
        print("Realm already supports separate usernames, email login, optional names and both Android callbacks.")
        return
    print(f"Profile update required: {bool(required_names)}. Realm update required: {email_as_username}.")
    print(f"Android callback update required: {bool(missing_callbacks)}.")
    print(f"Registration password step update required: {password_changed}.")
    if not apply:
        return

    if required_names:
        for field in required_names:
            del field["required"]
        admin("kalorie/users/profile", profile)
    if password_changed:
        password_settings["config"] = {**(password_settings.get("config") or {}), REGISTER_PASSWORD: "true"}
        admin(password_path, password_settings, method=password_method)
    if email_as_username:
        admin("kalorie", {"registrationEmailAsUsername": False})
    if missing_callbacks:
        admin(client_path, {"redirectUris": redirects + missing_callbacks})
    email_as_username, _, required_names = migration_state(admin)
    _, updated_redirects, missing_callbacks = android_client_state(admin)
    _, _, _, password_changed = registration_password_state(admin)
    if email_as_username or required_names or missing_callbacks or password_changed or not set(redirects).issubset(updated_redirects):
        raise ValueError("The username migration did not take effect.")
    print("Username migration verified.")


def assign_username(admin, user_id, username, *, apply):
    realm = realm_state(admin)
    if realm["registrationEmailAsUsername"]:
        raise ValueError("Migrate the realm before assigning a username to a legacy account.")

    path = f"kalorie/users/{user_id}"
    user = admin(path)
    email = user.get("email")
    if user.get("id") != str(user_id) or not email or user.get("emailVerified") is not True:
        raise ValueError("The specified account must have a verified email.")
    if user.get("username") == username:
        print("The account already has the requested username.")
        return
    if (user.get("username") or "").lower() != email.lower():
        raise ValueError("The account already has a separate username.")
    query = urllib.parse.urlencode({"username": username, "exact": "true"})
    if admin(f"kalorie/users?{query}"):
        raise ValueError("The requested username is already in use.")
    if not apply:
        print("The verified legacy account is eligible for a username update.")
        return

    # Keycloak requires this realm setting for administrative updates to existing usernames.
    edit_enabled = realm.get("editUsernameAllowed") is True
    try:
        if not edit_enabled:
            admin("kalorie", {"editUsernameAllowed": True})
        admin(path, {"username": username})
    finally:
        if not edit_enabled:
            admin("kalorie", {"editUsernameAllowed": False})

    updated = admin(path)
    if (
        updated.get("id") != str(user_id)
        or updated.get("username") != username
        or updated.get("email") != email
        or updated.get("emailVerified") is not True
    ):
        raise ValueError("Could not verify the username and mail address on the existing account.")
    print("Username assigned to the existing account.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    connection = parser.add_mutually_exclusive_group(required=True)
    connection.add_argument("--origin", help="HTTPS origin serving the Keycloak Admin API")
    connection.add_argument("--private-keycloak", action="store_true", help="Use the private Keycloak service on Compose")
    parser.add_argument("--ca-file")
    parser.add_argument("--apply", action="store_true", help="Apply the change. The default checks the current state.")
    parser.add_argument("--user-id", type=uuid.UUID, help="Keycloak ID of a verified legacy account")
    parser.add_argument("--username", help="Separate username to assign to that account")
    args = parser.parse_args()
    if (args.user_id is None) != (args.username is None):
        parser.error("--user-id and --username must be provided together")
    if args.username is not None:
        args.username = args.username.strip()
        if not USERNAME.fullmatch(args.username):
            parser.error("--username must match the registration username rules")
        args.username = args.username.lower()

    forwarded = {}
    if args.private_keycloak:
        if args.ca_file:
            parser.error("--ca-file applies only to --origin")
        origin = "http://keycloak:8080"
        forwarded = {"X-Forwarded-Proto": "https"}
        opener = urllib.request.build_opener(NoRedirect(), urllib.request.ProxyHandler({}))
    else:
        parsed = urllib.parse.urlsplit(args.origin)
        if (
            parsed.scheme != "https"
            or not parsed.hostname
            or parsed.username is not None
            or parsed.path not in ("", "/")
            or parsed.query
            or parsed.fragment
        ):
            parser.error("--origin must be an HTTPS origin without credentials or a path")
        origin = args.origin.rstrip("/")
        opener = urllib.request.build_opener(
            NoRedirect(), urllib.request.HTTPSHandler(context=ssl.create_default_context(cafile=args.ca_file))
        )

    def private_token():
        credentials = {
            "username": os.environ.get("KEYCLOAK_MIGRATION_ADMIN_USERNAME"),
            "password": os.environ.get("KEYCLOAK_MIGRATION_ADMIN_PASSWORD"),
        }
        if not all(credentials.values()):
            parser.error("Configure the Keycloak deployment migration administrator")
        data = urllib.parse.urlencode({"client_id": "admin-cli", "grant_type": "password", **credentials}).encode()
        request = urllib.request.Request(origin + "/realms/master/protocol/openid-connect/token", data, forwarded)
        with opener.open(request, timeout=30) as response:
            return json.load(response)["access_token"]

    def admin_request(path, update, method, access_token):
        base = origin + "/admin/realms/"
        headers = {**forwarded, "Authorization": f"Bearer {access_token}", "Accept": "application/json"}
        request = urllib.request.Request(base + path, headers=headers)
        if update is not None:
            request = urllib.request.Request(
                base + path, json.dumps(update).encode(), {**headers, "Content-Type": "application/json"}, method=method
            )
        with opener.open(request, timeout=30) as response:
            return json.load(response) if update is None else None

    def admin(path, update=None, *, method="PUT"):
        nonlocal token
        try:
            return admin_request(path, update, method, token)
        except urllib.error.HTTPError as error:
            if not args.private_keycloak or error.code != 401:
                raise
        token = private_token()
        return admin_request(path, update, method, token)

    try:
        if args.private_keycloak:
            token = private_token()
        else:
            token = (getpass.getpass("Keycloak administrator access token: ") if sys.stdin.isatty() else sys.stdin.readline()).strip()
            if not token:
                parser.error("Provide a Keycloak administrator access token")
        if args.user_id is None:
            migrate(admin, apply=args.apply)
        else:
            assign_username(admin, args.user_id, args.username, apply=args.apply)
    except urllib.error.HTTPError as error:
        parser.exit(1, f"Keycloak Admin API returned HTTP {error.code}.\n")
    except (ValueError, KeyError, urllib.error.URLError) as error:
        parser.exit(1, f"Could not migrate the realm: {error}\n")


if __name__ == "__main__":
    main()
