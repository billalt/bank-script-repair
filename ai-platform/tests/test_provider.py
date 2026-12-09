import json
import os
import unittest
from unittest.mock import patch

import httpx

from repair_worker.contracts import Assessment
from repair_worker.investigation import InvestigationDecision, parse_decision
from repair_worker.provider import OpenAIProvider


class ProviderTest(unittest.IsolatedAsyncioTestCase):
    async def complete_response(self, document):
        with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-test-value"}):
            provider = OpenAIProvider()
        async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: httpx.Response(200, json=document))) as http:
            await provider.client.close()
            provider.client._client = http
            return await provider.complete("gpt-5.4-mini", "system", "{}", InvestigationDecision, 1600)

    async def test_extracts_only_final_structured_message_with_reasoning_and_commentary(self):
        from openai.types.responses import Response

        text = '{"action":{"tool":"RUN_EVIDENCE","arguments":{"offset":0}}}'
        document = response_fixture(
            message(text, phase="commentary"),
            {"id": "rs_fixture", "type": "reasoning", "summary": []},
            message(text, phase="final_answer"),
        )
        legacy = Response.model_validate(document).output_text
        self.assertEqual((None, "OUTPUT_JSON_INVALID"), parse_decision(legacy, InvestigationDecision))
        reply = await self.complete_response(document)
        self.assertEqual("SUCCESS", reply.outcome)
        self.assertEqual(text, reply.text)
        self.assertIsNone(parse_decision(reply.text, InvestigationDecision)[1])

    async def test_diagnoses_incomplete_refused_missing_and_ambiguous_outputs(self):
        refusal = message("", phase="final_answer")
        refusal["content"] = [{"type": "refusal", "refusal": "Synthetic refusal."}]
        cases = [
            (response_fixture(status="incomplete", incomplete_details={"reason": "max_output_tokens"}),
             "INVALID_OUTPUT", "OUTPUT_TOKEN_LIMIT"),
            (response_fixture(status="incomplete", incomplete_details={"reason": "content_filter"}),
             "INVALID_OUTPUT", "OUTPUT_CONTENT_FILTER"),
            (response_fixture(message("Working.", phase="commentary")), "INVALID_OUTPUT", "OUTPUT_NO_FINAL"),
            (response_fixture(message("{}"), message("{}")), "INVALID_OUTPUT", "OUTPUT_AMBIGUOUS_FINAL"),
            (response_fixture(refusal), "REFUSAL", "PROVIDER_REFUSAL"),
            (response_fixture(status="failed"), "PROVIDER_FAILED", "PROVIDER_RESPONSE_STATE"),
        ]
        for document, outcome, reason in cases:
            with self.subTest(reason=reason):
                reply = await self.complete_response(document)
                self.assertEqual((outcome, reason, ""), (reply.outcome, reply.diagnostic, reply.text))

    async def test_requests_are_stateless_tool_free_and_constrained(self):
        observed = []

        async def fake_api(request):
            observed.append((request.url, json.loads(request.content)))
            return httpx.Response(200, headers={"x-request-id": "req_fixture"}, json={
                "id": "resp_fixture", "status": "completed", "output": [
                    {"type": "message", "role": "assistant", "content": [
                        {"type": "output_text", "text": "{}", "annotations": []}]}],
                "usage": {"input_tokens": 100, "output_tokens": 20, "total_tokens": 120},
            })

        with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-test-value",
                                     "OPENAI_BASE_URL": "https://wrong.example/v1"}):
            provider = OpenAIProvider()
        async with httpx.AsyncClient(transport=httpx.MockTransport(fake_api)) as http:
            await provider.client.close()
            provider.client._client = http
            reply = await provider.complete("gpt-6.2-sol", "system", "{}", Assessment, 1000)

        self.assertEqual(reply.outcome, "SUCCESS")
        url, request = observed[0]
        self.assertEqual(str(url), "https://api.openai.com/v1/responses")
        self.assertFalse(request["store"])
        self.assertEqual(request["tools"], [])
        self.assertEqual(request["max_output_tokens"], 1000)
        self.assertTrue(request["text"]["format"]["strict"])
        self.assertNotIn("reasoning", request)

    async def test_comparison_can_pin_low_reasoning_and_capture_billable_cache_writes(self):
        seen = []

        async def respond(request):
            seen.append(json.loads(request.content))
            fixture = response_fixture(message("{}"))
            fixture["usage"]["input_tokens_details"]["cache_write_tokens"] = 80
            return httpx.Response(200, json=fixture)

        with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-test-value"}):
            provider = OpenAIProvider(reasoning_effort="low")
        async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
            await provider.client.close()
            provider.client._client = http
            reply = await provider.complete("gpt-6.2-sol", "system", "{}", Assessment, 1600)
        self.assertEqual({"effort": "low"}, seen[0]["reasoning"])
        self.assertEqual([], seen[0]["tools"])
        self.assertFalse(seen[0]["store"])
        self.assertEqual(80, reply.cache_write_input_tokens)
        self.assertEqual(8, reply.reasoning_tokens)

    async def test_throttling_does_not_trigger_an_sdk_retry(self):
        calls = []

        async def rate_limited(request):
            calls.append(request.url)
            return httpx.Response(429, headers={"retry-after": "7"},
                                  json={"error": {"message": "fixture throttle", "type": "rate_limit"}})

        with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-test-value"}):
            provider = OpenAIProvider()
        async with httpx.AsyncClient(transport=httpx.MockTransport(rate_limited)) as http:
            await provider.client.close()
            provider.client._client = http
            reply = await provider.complete("gpt-6.2-sol", "system", "{}", Assessment, 1000)
        self.assertEqual(len(calls), 1)
        self.assertEqual(reply.outcome, "RETRYABLE")
        self.assertEqual(reply.retry_after, 7)


def message(text, phase=None):
    return {"type": "message", "id": "msg_fixture", "role": "assistant", "status": "completed", "phase": phase,
            "content": [{"type": "output_text", "text": text, "annotations": []}]}


def response_fixture(*items, **fields):
    return {"id": "resp_fixture", "object": "response", "created_at": 0, "model": "gpt-5.4-mini",
            "status": "completed", "output": list(items), "tools": [], "tool_choice": "auto", "parallel_tool_calls": False,
            "usage": {"input_tokens": 100, "input_tokens_details": {"cached_tokens": 0, "cache_write_tokens": 0},
                      "output_tokens": 50, "output_tokens_details": {"reasoning_tokens": 8}, "total_tokens": 150},
            **fields}
