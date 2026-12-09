import argparse
import io
import json
import subprocess
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from monitor_signals import (
    BREVO_FIELDS,
    QUEUE_FIELDS,
    SignalError,
    brevo_problems,
    brevo_stats,
    local_signals,
    queue_problems,
    smtp_log_counts,
)


class MonitorSignalsTests(unittest.TestCase):
    def test_brevo_aggregate_uses_read_only_endpoint_and_whitelists_values(self):
        source = {
            **dict.fromkeys(BREVO_FIELDS, 0),
            "requests": 9,
            "delivered": 7,
            "hardBounces": 2,
            "message": "synthetic-person@example.test",
        }
        opener = Mock()
        opener.open.return_value = io.BytesIO(json.dumps(source).encode())
        report = brevo_stats("synthetic-key", 2, opener=opener)
        request = opener.open.call_args.args[0]
        self.assertEqual(request.get_method(), "GET")
        self.assertEqual(
            request.full_url,
            "https://api.brevo.com/v3/smtp/statistics/aggregatedReport?days=2",
        )
        self.assertEqual(request.get_header("Api-key"), "synthetic-key")
        self.assertNotIn("message", report)
        self.assertTrue(brevo_problems(report, 2))
        self.assertFalse(brevo_problems(report, 3))

    def test_brevo_incomplete_response_does_not_count_as_healthy(self):
        opener = Mock()
        opener.open.return_value = io.BytesIO(b'{"requests": 4, "delivered": 4}')
        with self.assertRaises(SignalError):
            brevo_stats("synthetic-key", 2, opener=opener)

    def test_worker_queue_thresholds_and_disabled_release(self):
        empty = dict.fromkeys(QUEUE_FIELDS, 0)
        overdue = {**empty, "oldest_ready_seconds": 120, "past_deadline": 1}
        active = {"max_ready": 10, "max_wait_seconds": 120}
        self.assertEqual(queue_problems(empty, True, True, **active), [])
        self.assertEqual(queue_problems(overdue, False, False, **active), [])
        self.assertEqual(len(queue_problems(overdue, True, False, **active)), 3)
        self.assertEqual(
            len(queue_problems({**empty, "ready": 10}, True, True, **active)), 1
        )

    def test_counts_only_smtp_submission_markers(self):
        logs = (
            "WARN [provider] CALORIE_SMTP_REGISTRATION_SEND_FAILED\n"
            'WARN [org.keycloak.events] type="SEND_RESET_PASSWORD_ERROR", realmName="kalorie", '
            'error="email_send_failed", username="synthetic-person@example.test"\n'
            'WARN [org.keycloak.events] type="RESET_PASSWORD_ERROR", error="expired_code"\n'
        )
        self.assertEqual(
            smtp_log_counts(logs), {"registration_failures": 1, "reset_failures": 1}
        )

    def test_local_probe_reports_without_returning_raw_logs(self):
        queue = {**dict.fromkeys(QUEUE_FIELDS, 0), "enabled": True}
        args = argparse.Namespace(
            runtime_env=Path(__file__),
            public_host="example.test",
            revision="a" * 40,
            max_ready=10,
            max_wait_seconds=120,
        )
        with patch(
            "monitor_signals.subprocess.run",
            side_effect=[
                subprocess.CompletedProcess([], 0, "api\nkeycloak\n"),
                subprocess.CompletedProcess([], 0, json.dumps(queue)),
                subprocess.CompletedProcess([], 0, "synthetic-person@example.test\n"),
            ],
        ):
            report = local_signals(args)
        self.assertFalse(report["ai_queue"]["worker_running"])
        self.assertEqual(len(report["problems"]), 1)
        self.assertNotIn("synthetic-person", json.dumps(report))


if __name__ == "__main__":
    unittest.main()
