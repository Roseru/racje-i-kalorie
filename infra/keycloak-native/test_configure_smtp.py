import contextlib
import io
import unittest

from configure_smtp import CheckError, configure, read_environment

ENVIRONMENT = {
    "CALORIE_SMTP_HOST": "smtp.example.test",
    "CALORIE_SMTP_PORT": "587",
    "CALORIE_SMTP_FROM": "sender@example.test",
    "CALORIE_SMTP_AUTH": "true",
    "CALORIE_SMTP_USER": "synthetic-user",
    "CALORIE_SMTP_PASSWORD": "synthetic-password",
    "CALORIE_SMTP_STARTTLS": "true",
    "CALORIE_SMTP_SSL": "false",
}


class ConfigureSmtpTests(unittest.TestCase):
    def test_write_only_smtp_and_repeat_with_rotated_password(self):
        desired = read_environment(ENVIRONMENT)
        realm = {
            "realm": "kalorie",
            "enabled": True,
            "registrationAllowed": True,
            "resetPasswordAllowed": True,
            "registrationFlow": "calorie-email-proof-v1",
            "smtpServer": {**desired, "replyTo": "support@example.test"},
            "displayName": "Racje i Kalorie",
        }
        updates = []

        def admin(path, update=None):
            self.assertEqual(path, "kalorie")
            if update is not None:
                self.assertEqual(update.keys(), {"smtpServer"})
                updates.append(update)
                realm.update(update)
                return None
            return {
                **realm,
                "smtpServer": {**realm["smtpServer"], "password": "**********"},
            }

        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            configure(admin, desired, apply=False)
            self.assertEqual(updates, [])
            configure(admin, desired, apply=True)
            configure(admin, desired, apply=True)
            configure(admin, {**desired, "password": "synthetic-rotated"}, apply=True)
        self.assertEqual(updates[0], updates[1])
        self.assertEqual(updates[2]["smtpServer"]["password"], "synthetic-rotated")
        self.assertEqual(realm["smtpServer"]["replyTo"], "support@example.test")
        self.assertEqual(realm["displayName"], "Racje i Kalorie")
        self.assertNotIn("synthetic-", output.getvalue())

    def test_incomplete_or_masked_deployment_credentials_fail(self):
        for password in ("", "**********", "${CALORIE_SMTP_PASSWORD}"):
            with self.subTest(password=password), self.assertRaises(CheckError):
                read_environment({**ENVIRONMENT, "CALORIE_SMTP_PASSWORD": password})

    def test_unchanged_admin_readback_fails_after_write(self):
        desired = read_environment(ENVIRONMENT)
        realm = {
            "realm": "kalorie",
            "enabled": True,
            "registrationAllowed": True,
            "resetPasswordAllowed": True,
            "registrationFlow": "calorie-email-proof-v1",
            "smtpServer": {**desired, "host": "outdated.example.test"},
        }
        with self.assertRaisesRegex(CheckError, "differ from the deployment"):
            configure(lambda path, update=None: realm, desired, apply=True)


if __name__ == "__main__":
    unittest.main()
