import unittest

from check_public_mail import (
    CheckError,
    ResetPage,
    check_smtp_settings,
    origin_for,
    reset_link,
)

ISSUER = "https://id.example.test/realms/kalorie"


class PublicMailTests(unittest.TestCase):
    def test_exact_https_issuer(self):
        self.assertEqual(origin_for(ISSUER), "https://id.example.test")
        for issuer in (
            ISSUER.replace("https:", "http:"),
            ISSUER.replace("id.example", "user:secret@id.example"),
            ISSUER + "/",
            ISSUER + "?x=y",
            ISSUER + "#login",
        ):
            with self.subTest(issuer=issuer), self.assertRaises(CheckError):
                origin_for(issuer)

    def test_reset_link_origin_path_and_token(self):
        url = ISSUER + "/login-actions/action-token?key=synthetic-secret"
        self.assertEqual(reset_link(ISSUER, url), url)
        for rejected in (
            url.replace("id.example.test", "tracker.example.test"),
            url.replace("action-token", "required-action"),
            url.replace("/kalorie/", "/other/"),
            url.partition("?")[0],
            url + "&key=duplicate",
        ):
            with self.subTest(url=rejected), self.assertRaises(CheckError):
                reset_link(ISSUER, rejected)

    def test_standard_keycloak_reset_page(self):
        parser = ResetPage()
        parser.feed(f"""
            <a href="{ISSUER}/login-actions/reset-credentials?client_id=calorie-android&amp;tab_id=123">Reset</a>
            <form id="kc-reset-password-form" action="{ISSUER}/login-actions/reset-credentials"></form>
            <form id="kc-passwd-update-form" action="{ISSUER}/login-actions/required-action"></form>
        """)
        self.assertTrue(parser.forgot.endswith("client_id=calorie-android&tab_id=123"))
        self.assertEqual(parser.reset, ISSUER + "/login-actions/reset-credentials")
        self.assertEqual(parser.update, ISSUER + "/login-actions/required-action")

    def test_smtp_readiness_modes_and_secret_free_errors(self):
        settings = {
            "host": "smtp.example.test",
            "port": "587",
            "from": "sender@example.test",
            "auth": "true",
            "starttls": "true",
            "ssl": "false",
            "user": "sender",
            "password": "**********",
        }
        realm = {
            "realm": "kalorie",
            "enabled": True,
            "registrationAllowed": True,
            "resetPasswordAllowed": True,
            "registrationFlow": "calorie-email-proof-v1",
        }
        check_smtp_settings({**realm, "smtpServer": settings})
        check_smtp_settings(
            {
                **realm,
                "smtpServer": {
                    **settings,
                    "port": "465",
                    "starttls": "false",
                    "ssl": "true",
                },
            }
        )
        for invalid in (
            {"auth": "false"},
            {"authType": "token"},
            {"debug": "true"},
            {"ssl": "true"},
            {"starttls": "false"},
            {"host": "${CALORIE_SMTP_HOST}"},
            {"port": "65536"},
            {"user": ""},
            {"password": " ${SYNTHETIC_SECRET} "},
        ):
            with self.subTest(invalid=invalid):
                with self.assertRaises(CheckError) as raised:
                    check_smtp_settings(
                        {**realm, "smtpServer": {**settings, **invalid}}
                    )
                self.assertNotIn("SYNTHETIC_SECRET", str(raised.exception))
        with self.assertRaisesRegex(CheckError, "password reset"):
            check_smtp_settings(
                {**realm, "resetPasswordAllowed": False, "smtpServer": settings}
            )


if __name__ == "__main__":
    unittest.main()
