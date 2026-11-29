import json
from pathlib import Path
from decimal import Decimal
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

from issue_29_decisions_capture import (
    MODEL, TOKENS_PER_CALL, DispatchStarted, USD_PER_CALL, capture, encode, post, read_key, safe_response,
)


class DecisionsCaptureTest(unittest.TestCase):
    requests = [
        {"id": f"c0{index}", "requestSha256": str(index) * 64, "request": {"input": f"fixture {index}"}}
        for index in (1, 2)
    ]
    response = {"model": MODEL, "usage": {"input_tokens": 92, "output_tokens": 0}}

    def setUp(self):
        workspace = self.enterContext(TemporaryDirectory())
        self.directory = Path(workspace) / "capture"

    def run_capture(self, send, usd=USD_PER_CALL * 2, tokens=TOKENS_PER_CALL * 2):
        return capture(self.directory, self.requests, "fixture-key", usd, tokens, send)

    def test_dollar_and_token_denial_happen_before_reservation_or_transport(self):
        send = Mock()
        for usd, tokens in [(Decimal("0.99"), TOKENS_PER_CALL * 2), (Decimal("1"), TOKENS_PER_CALL)]:
            with self.assertRaisesRegex(ValueError, "budget_denied"):
                self.run_capture(send, usd, tokens)
            self.assertFalse(self.directory.exists())
        send.assert_not_called()

    def test_reservation_is_durable_before_call_and_run_cannot_be_replayed(self):
        def inspect_reservation(body, key):
            self.assertTrue((self.directory / "reservation.json").exists())
            self.assertEqual("fixture-key", key)
            return self.response, None

        send = Mock(side_effect=inspect_reservation)
        self.assertEqual(2, self.run_capture(send)["attempts"])
        self.assertEqual(2, send.call_count)
        self.assertEqual(encode(self.requests[0]["request"]), send.call_args_list[0].args[0])
        captures = json.loads((self.directory / "captures.json").read_text())
        self.assertEqual({"c01", "c02"}, captures["cases"].keys())
        self.assertTrue(all("failure" not in attempt for attempt in captures["cases"].values()))
        self.assertIsNone(captures["observedBilledUsd"])
        with self.assertRaises(FileExistsError):
            self.run_capture(send)
        self.assertEqual(2, send.call_count)

    def test_failure_halts_without_retry_and_preserves_attempt_status_and_latency(self):
        for response, outcome in [
            ((None, "http_403"), "http_403"),
            (({"usage": {}}, None), "usage_unavailable"),
            (({"usage": {"input_tokens": TOKENS_PER_CALL, "output_tokens": 1}}, None),
             "usage_exceeds_reservation"),
        ]:
            with self.subTest(outcome=outcome):
                self.directory = self.directory.with_name(outcome)
                send = Mock(return_value=response)
                summary = self.run_capture(send)
                self.assertEqual(outcome, summary["stop"])
                self.assertEqual(1, summary["attempts"])
                send.assert_called_once()
                captures = json.loads((self.directory / "captures.json").read_text())
                attempt = captures["cases"]["c01"]
                self.assertEqual(response[0], attempt["response"])
                self.assertEqual(outcome, attempt["failure"])
                self.assertGreaterEqual(attempt["elapsedMs"], 0)

    def test_transport_posts_once_to_openai_and_follows_no_redirect(self):
        with patch("issue_29_decisions_capture.http.client.HTTPSConnection") as client:
            connection = client.return_value
            connection.getresponse.return_value.status = 307
            self.assertEqual((None, "http_307"), post(b"{}", "fixture-key"))
            client.assert_called_once_with("api.openai.com", timeout=10)
            connection.request.assert_called_once_with("POST", "/v1/decisions", b"{}", {
                "Content-Type": "application/json", "Authorization": "Bearer fixture-key",
            })
            connection.getresponse.return_value.read.assert_not_called()

    def test_unexpected_model_keeps_usage_and_stops(self):
        with patch("issue_29_decisions_capture.http.client.HTTPSConnection") as client:
            reply = client.return_value.getresponse.return_value
            reply.status = 200
            reply.read.return_value = json.dumps({
                "model": "gpt-6-luna-2026-11-01", "usage": {"input_tokens": 92, "output_tokens": 0},
            }).encode()
            reply.getheader.return_value = ""
            captured, failure = post(b"{}", "fixture-key")
        self.assertEqual("unexpected_model", failure)
        self.assertEqual("gpt-6-luna-2026-11-01", captured["model"])
        self.assertEqual({"input_tokens": 92, "output_tokens": 0}, captured["usage"])

    def test_send_exception_is_recorded_as_failed_attempt(self):
        summary = self.run_capture(Mock(side_effect=RecursionError()))
        self.assertEqual("send_error", summary["stop"])
        captures = json.loads((self.directory / "captures.json").read_text())
        self.assertEqual("send_error", captures["cases"]["c01"]["failure"])
        self.assertTrue((self.directory / "outcome.json").exists())

    def test_evidence_write_failure_reports_that_dispatch_started(self):
        send = Mock(return_value=(self.response, None))
        with patch("issue_29_decisions_capture.save", side_effect=[None, None, OSError("disk full")]):
            with self.assertRaises(DispatchStarted):
                self.run_capture(send)
        send.assert_called_once()

    def test_response_keeps_only_expected_fields_and_preserves_ambiguity(self):
        decision = {
            "model": MODEL, "text": "discarded",
            "answers": [
                {"name": "advisory_route", "type": "choice", "choice": "INFORMATIONAL", "confidence": 0.95}
            ],
            "usage": {"input_tokens": 92, "output_tokens": 0, "unknown": "discarded"},
        }
        captured = safe_response(decision)
        self.assertEqual(decision["answers"], captured["answers"])
        self.assertNotIn("text", captured)
        self.assertNotIn("unknown", captured["usage"])
        decision["answers"] += [None]
        self.assertEqual([], safe_response(decision)["answers"])

    def test_key_file_permissions_are_checked(self):
        key = self.directory.with_name("test.key")
        key.write_text("fixture-key\n")
        key.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "key_file_must_be_private"):
            read_key(key)
        key.chmod(0o600)
        self.assertEqual("fixture-key", read_key(key))
        link = key.with_suffix(".link")
        link.symlink_to(key)
        with self.assertRaises(OSError):
            read_key(link)


if __name__ == "__main__":
    unittest.main()
