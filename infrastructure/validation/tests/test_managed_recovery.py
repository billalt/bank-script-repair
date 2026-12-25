from http.client import RemoteDisconnected
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import uuid

import managed_transport
import managed_worker
from worker import STAGES


class ManagedValidationRecoveryTest(unittest.TestCase):
    def test_unavailable_claim_keeps_polling_and_authentication_error_stops(self):
        options = SimpleNamespace(port=8083, once=False)
        with patch.object(managed_worker, "validate_one", side_effect=[
            managed_transport.ValidationApiError(503), None, managed_transport.ValidationApiError(401)
        ]) as work, patch.object(managed_worker, "sleep") as pause:
            with self.assertRaisesRegex(managed_transport.ValidationApiError, "401"):
                managed_worker.run(options, "fixture")
            self.assertEqual(3, work.call_count)
            self.assertEqual([2, 2], [call.args[0] for call in pause.call_args_list])

    def test_lost_finish_reply_retries_same_claim_and_report(self):
        options = SimpleNamespace(port=8083)
        job = str(uuid.uuid4())
        claim = {"candidate": {"job": job}, "profile": "TRANSACTIONS", "key": str(uuid.uuid4())}
        report = {"code": "OK", "stage": "FAILURE", "passed": list(STAGES)}
        outcome = {"state": "PASSED"}
        with patch.object(managed_worker, "request", side_effect=[
            claim, managed_transport.ValidationApiError(503), outcome
        ]) as api, patch.object(managed_worker, "validate", return_value=report) as check, patch.object(managed_worker, "sleep"):
            self.assertEqual(outcome, managed_worker.validate_one(options, "fixture"))
            check.assert_called_once()
            self.assertEqual(api.call_args_list[-2], api.call_args_list[-1])
            self.assertEqual((8083, "fixture", job + "/finish", {"key": claim["key"], "report": report}),
                             api.call_args.args)

    def test_transport_classifies_disconnection_without_exposing_response_data(self):
        with patch.object(managed_transport.http.client, "HTTPConnection") as connection:
            connection.return_value.getresponse.side_effect = RemoteDisconnected()
            with self.assertRaises(managed_transport.ValidationApiError) as error:
                managed_transport.request(8083, "fixture", "claim")
            self.assertEqual(503, error.exception.status)
            self.assertTrue(error.exception.retryable)
            connection.return_value.close.assert_called_once()
