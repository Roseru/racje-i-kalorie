from urllib.parse import parse_qs, urlsplit

from fastapi.testclient import TestClient

from calorie_app.core.config import Settings
from calorie_app.main import create_app


def settings(**values):
    return Settings(
        _env_file=None,
        database_url="postgresql+psycopg://localhost/demo",
        public_support_email=values.get("email"),
        public_operator_name=values.get("operator"),
    )


def test_public_deletion_is_reachable_without_a_session():
    app = create_app(settings(email="support+demo@example.org", operator="Test & Demo"))
    with TestClient(app) as client:
        privacy = client.get("/api/v1/privacy")
        deletion = client.get("/api/v1/account-deletion")
    assert privacy.status_code == deletion.status_code == 200
    assert 'href="account-deletion"' in privacy.text
    assert "OpenAI" in privacy.text
    assert "Test &amp; Demo" in deletion.text
    link = deletion.text.split('href="', 1)[1].split('"', 1)[0]
    target = urlsplit(link)
    assert (target.scheme, target.path) == ("mailto", "support+demo@example.org")
    assert "usunięcie konta" in parse_qs(target.query)["subject"][0]


def test_missing_operator_contact_is_detectable_before_promotion():
    with TestClient(create_app(settings())) as client:
        for path in ("privacy", "account-deletion"):
            assert client.get("/api/v1/" + path).status_code == 503
