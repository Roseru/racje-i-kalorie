"""Create one ordinary Keycloak demo account with credentials entered at the terminal."""

import argparse
import json
import re
import ssl
import sys
from getpass import getpass
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener


class ProvisionError(Exception):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def https_url(value):
    parsed = urlsplit(value.rstrip("/"))
    if (
        parsed.scheme != "https"
        or not parsed.hostname
        or parsed.username is not None
        or parsed.query
        or parsed.fragment
    ):
        raise ProvisionError(
            "Podaj prawidłowy adres HTTPS bez poświadczeń, parametrów i fragmentu."
        )
    return parsed


def issuer_parts(issuer):
    parsed = https_url(issuer)
    base, separator, realm = parsed.path.rpartition("/realms/")
    if not separator or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", realm) or realm == "master":
        raise ProvisionError("Podaj adres HTTPS wystawcy w postaci https://HOST/realms/REALM_DEMO.")
    return f"https://{parsed.netloc}{base}", realm


class Keycloak:
    def __init__(self, base, realm, ca_file):
        self.base = base
        self.admin_path = f"/admin/realms/{realm}"
        context = ssl.create_default_context(cafile=ca_file)
        self.opener = build_opener(NoRedirect(), HTTPSHandler(context=context))
        self.token = None

    def request(self, method, path, *, step, payload=None, form=None):
        headers = {"Accept": "application/json"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        data = None
        if form is not None:
            headers["Content-Type"] = "application/x-www-form-urlencoded"
            data = urlencode(form).encode()
        if payload is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(payload).encode()
        request = Request(self.base + path, data=data, method=method, headers=headers)
        try:
            with self.opener.open(request, timeout=15) as result:
                content = result.read()
                return (json.loads(content) if content else None), result.headers
        except HTTPError as error:
            if error.code == 409 and step == "tworzenie konta":
                raise ProvisionError("Login lub adres e-mail jest już zajęty.") from None
            raise ProvisionError(f"{step}: Keycloak odpowiedział HTTP {error.code}.") from None
        except (URLError, TimeoutError, ValueError):
            raise ProvisionError(
                f"{step}: sprawdź adres, certyfikat i dostępność Keycloak."
            ) from None

    def authenticate(self, username, password):
        result, _ = self.request(
            "POST",
            "/realms/master/protocol/openid-connect/token",
            step="logowanie operatora",
            form={
                "grant_type": "password",
                "client_id": "admin-cli",
                "username": username,
                "password": password,
            },
        )
        if not isinstance(result, dict) or not result.get("access_token"):
            raise ProvisionError("Keycloak nie zwrócił tokenu operatora.")
        self.token = result["access_token"]

    def admin(self, method, path, *, step, payload=None):
        return self.request(method, self.admin_path + path, step=step, payload=payload)


def create_account(keycloak, username, email, password, *, verified_demo_email=False):
    username = username.strip().lower()
    if not re.fullmatch(r"[a-z0-9][a-z0-9._-]{2,31}", username):
        raise ProvisionError("Wpisz nazwę z 3–32 liter ASCII, cyfr, kropek, myślników lub podkreśleń.")
    if len(password) < 12:
        raise ProvisionError("Hasło konta demo musi mieć co najmniej 12 znaków.")
    if verified_demo_email and not email.lower().endswith(".invalid"):
        raise ProvisionError("Oznaczenie e-maila jako zweryfikowany wymaga domeny .invalid.")
    realm, _ = keycloak.admin("GET", "", step="odczyt reguł realmu")
    login = email if realm.get("registrationEmailAsUsername") else username
    clients, _ = keycloak.admin("GET", "/clients?clientId=calorie-api", step="odczyt klienta API")
    if len(clients) != 1 or clients[0]["clientId"] != "calorie-api":
        raise ProvisionError("W realmie demo brakuje klienta calorie-api.")
    client_id = quote(clients[0]["id"], safe="")
    role, _ = keycloak.admin("GET", f"/clients/{client_id}/roles/user", step="odczyt roli user")
    _, headers = keycloak.admin(
        "POST",
        "/users",
        step="tworzenie konta",
        payload={
            "username": login,
            "email": email,
            "emailVerified": verified_demo_email,
            "firstName": username,
            "lastName": "Demo",
            "enabled": False,
        },
    )
    location = urlsplit(headers.get("Location", "")).path
    user_id = location.rpartition("/")[2]
    if not re.fullmatch(r"[A-Za-z0-9_.-]+", user_id):
        raise ProvisionError(
            "Keycloak nie podał identyfikatora. Sprawdź listę wyłączonych kont demo."
        )
    user_path = f"/users/{user_id}"
    role_path = f"{user_path}/role-mappings/clients/{client_id}"
    try:
        keycloak.admin("POST", role_path, step="nadawanie roli user", payload=[role])
        assigned, _ = keycloak.admin(
            "GET", role_path + "/composite", step="weryfikacja uprawnień API"
        )
        if {item["name"] for item in assigned} != {"user"}:
            raise ProvisionError("Konto demo ma nieoczekiwane uprawnienia API.")
        managers, _ = keycloak.admin(
            "GET", "/clients?clientId=realm-management", step="odczyt klienta administracji"
        )
        if len(managers) != 1 or managers[0]["clientId"] != "realm-management":
            raise ProvisionError("Nie można zweryfikować uprawnień administracji realmu.")
        manager_id = quote(managers[0]["id"], safe="")
        management, _ = keycloak.admin(
            "GET",
            f"{user_path}/role-mappings/clients/{manager_id}/composite",
            step="weryfikacja uprawnień administracji",
        )
        if management:
            raise ProvisionError("Konto demo odziedziczyło uprawnienia administracyjne Keycloak.")
        keycloak.admin(
            "PUT",
            user_path + "/reset-password",
            step="ustawianie hasła",
            payload={"type": "password", "value": password, "temporary": False},
        )
        keycloak.admin("PUT", user_path, step="włączanie konta", payload={"enabled": True})
    except ProvisionError as error:
        # A timed-out final request can leave an enabled, fully checked account.
        raise ProvisionError(
            f"{error} Sprawdź konto {login} w realmie demo przed ponowieniem."
        ) from None


def main():
    for stream in (sys.stdout, sys.stderr):
        if not stream.isatty():
            stream.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--issuer", required=True, help="HTTPS URL wystawcy dla realmu demo")
    parser.add_argument("--admin-url", help="opcjonalny bazowy adres HTTPS Keycloak dla operatora")
    parser.add_argument("--ca-file", help="opcjonalny plik PEM z CA dla środowiska lokalnego")
    parser.add_argument(
        "--verified-demo-email",
        action="store_true",
        help="oznacz jawnie fikcyjny e-mail .invalid jako zweryfikowany w Keycloak",
    )
    args = parser.parse_args()
    try:
        base, realm = issuer_parts(args.issuer)
        if args.admin_url:
            base = https_url(args.admin_url).geturl()
        if not sys.stdin.isatty():
            raise ProvisionError(
                "Uruchom skrypt w interaktywnym terminalu, aby hasła pozostały ukryte."
            )
        print(f"Realm docelowy: {realm} na {base}")
        username = input("Nazwa użytkownika konta demo (3–32 znaki): ").strip()
        email = input("Adres e-mail konta demo: ").strip()
        if not re.fullmatch(r"[^@\s]+@[^@\s]+\.[^@\s]+", email):
            raise ProvisionError("Wpisz poprawny testowy adres e-mail.")
        password = getpass("Hasło konta demo: ")
        if not password or password != getpass("Powtórz hasło konta demo: "):
            raise ProvisionError("Wpisane hasła nie są identyczne lub hasło jest puste.")
        keycloak = Keycloak(base, realm, args.ca_file)
        admin = input("Login operatora Keycloak (realm master): ").strip()
        if not admin:
            raise ProvisionError("Podaj login operatora.")
        keycloak.authenticate(admin, getpass("Hasło operatora: "))
        create_account(
            keycloak, username, email, password, verified_demo_email=args.verified_demo_email
        )
        print(f"Utworzono konto {email} z rolą calorie-api:user.")
        return 0
    except (ProvisionError, OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    except (EOFError, KeyboardInterrupt):
        parser.exit(1, "Przerwano tworzenie konta.\n")


if __name__ == "__main__":
    raise SystemExit(main())
