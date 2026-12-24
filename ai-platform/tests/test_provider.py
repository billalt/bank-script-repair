import json
import os
import unittest
from unittest.mock import patch

import httpx

from repair_worker.contracts import Assessment
from repair_worker.investigation import (EvidenceDecision, InitialInvestigationDecision,
                                         InvestigationDecision, parse_decision)
from repair_worker.java_repair import RepairDecision
from repair_worker.provider import (OpenAIProvider, SchemaContractError, _capture_response_status,
                                    strict_json_schema)


class ProviderTest(unittest.IsolatedAsyncioTestCase):
    async def test_all_production_schemas_are_recursively_strict_in_actual_responses_requests(self):
        schemas = (InitialInvestigationDecision, EvidenceDecision, InvestigationDecision, RepairDecision)
        sent = []

        async def transport(request):
            body = json.loads(request.content)
            schema = body["text"]["format"]["schema"]
            sent.append((body["text"]["format"]["name"], schema))
            def check(node):
                if isinstance(node, dict):
                    if isinstance(node.get("properties"), dict):
                        self.assertEqual(set(node["properties"]), set(node.get("required", [])))
                        self.assertIs(node.get("additionalProperties"), False)
                    for value in node.values(): check(value)
                elif isinstance(node, list):
                    for value in node: check(value)
            check(schema)
            return httpx.Response(200, json=response_fixture(message("{}")))

        with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-test-value"}):
            provider = OpenAIProvider()
        async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
            await provider.client.close()
            provider.client._client = http
            for schema in schemas:
                await provider.complete("gpt-6.2-sol", "fixture", "{}", schema, 1600)
        self.assertEqual(4, len(sent))
        resolve = sent[1][1]["$defs"]["ResolveSource"]
        self.assertIn("fromFile", resolve["required"])
        self.assertIn("null", json.dumps(resolve["properties"]["fromFile"]))

    async def test_invalid_schema_fails_before_any_provider_dispatch(self):
        class Invalid(Assessment):
            pass
        schema = Invalid.model_json_schema()
        schema["type"] = "string"
        calls = []
        async def dispatch(_request):
            calls.append(True)
            return httpx.Response(200, json=response_fixture(message("{}")))
        with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-test-value"}):
            provider = OpenAIProvider()
        async with httpx.AsyncClient(transport=httpx.MockTransport(dispatch)) as http:
            await provider.client.close()
            provider.client._client = http
            with self.assertRaises(SchemaContractError):
                await provider.complete("gpt-6.2-sol", "fixture", "{}",
                                        type("Broken", (), {"model_json_schema": staticmethod(lambda: schema)}), 1600)
        self.assertEqual([], calls)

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

    async def test_http_failures_have_bounded_categories_and_numeric_status_without_body(self):
        cases = {
            400: ("PROVIDER_FAILED", "PROVIDER_INVALID_REQUEST"),
            401: ("PROVIDER_FAILED", "PROVIDER_AUTHENTICATION"),
            403: ("PROVIDER_FAILED", "PROVIDER_PERMISSION"),
            404: ("PROVIDER_FAILED", "PROVIDER_INVALID_REQUEST"),
            408: ("RETRYABLE", "PROVIDER_TIMEOUT"),
            429: ("RETRYABLE", "PROVIDER_RATE_LIMIT"),
            500: ("RETRYABLE", "PROVIDER_UNAVAILABLE"),
            503: ("RETRYABLE", "PROVIDER_UNAVAILABLE"),
            599: ("RETRYABLE", "PROVIDER_UNAVAILABLE"),
        }
        for status, expected in cases.items():
            async def response(_request, status=status):
                return httpx.Response(status, headers={"retry-after":"999999", "x-request-id":"req_private"},
                                      json={"error":{"message":"sensitive provider body that must not persist",
                                                    "type":"synthetic"}})
            with self.subTest(status=status), patch.dict(os.environ, {"OPENAI_API_KEY":"synthetic-test-value"}):
                provider = OpenAIProvider()
                async with httpx.AsyncClient(transport=httpx.MockTransport(response)) as http:
                    await provider.client.close()
                    provider.client._client = http
                    reply = await provider.complete("gpt-6.2-sol", "system", "{}", InvestigationDecision, 1600)
                self.assertEqual(expected, (reply.outcome, reply.diagnostic))
                self.assertEqual(status, reply.provider_status)
                self.assertNotIn("sensitive", repr(reply))
                self.assertNotEqual("req_private", reply.request_id)

    async def test_timeout_and_provider_response_parsing_failure_are_distinguished(self):
        async def timeout(_request):
            raise httpx.ReadTimeout("synthetic timeout")
        async def malformed(_request):
            return httpx.Response(200, content=b"not-json", headers={"content-type":"application/json"})
        async def connection_error(_request):
            raise httpx.ConnectError("synthetic connection failure")
        for transport, status, category in ((timeout, None, "PROVIDER_TIMEOUT"),
                                            (connection_error, None, "PROVIDER_CONNECTION"),
                                            (malformed, 200, "PROVIDER_RESPONSE_PARSE")):
            with self.subTest(category=category), patch.dict(os.environ, {"OPENAI_API_KEY":"synthetic-test-value"}):
                provider = OpenAIProvider()
                async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
                    http.event_hooks["response"].append(_capture_response_status)
                    await provider.client.close()
                    provider.client._client = http
                    reply = await provider.complete("gpt-6.2-sol", "system", "{}", InvestigationDecision, 1600)
                self.assertEqual("PROVIDER_FAILED" if category.endswith("PARSE") else "RETRYABLE", reply.outcome)
                self.assertEqual(category, reply.diagnostic)
                self.assertEqual(status, reply.provider_status)

    async def test_first_and_followup_investigation_requests_share_valid_responses_api_envelope(self):
        observed = []
        async def respond(request):
            observed.append(json.loads(request.content))
            return httpx.Response(200, json=response_fixture(message("{}")))
        with patch.dict(os.environ, {"OPENAI_API_KEY":"synthetic-test-value"}):
            provider = OpenAIProvider(reasoning_effort="low")
        async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
            await provider.client.close()
            provider.client._client = http
            await provider.complete("gpt-6.2-sol", "initial instructions", '{"turns":[]}',
                                    InitialInvestigationDecision, 1600)
            await provider.complete("gpt-6.2-sol", "follow-up instructions", '{"turns":[{"receipt":"OK"}]}',
                                    InvestigationDecision, 1600)
        self.assertEqual(2, len(observed))
        for request in observed:
            self.assertEqual("gpt-6.2-sol", request["model"])
            self.assertEqual([], request["tools"])
            self.assertFalse(request["store"])
            self.assertEqual({"effort":"low"}, request["reasoning"])
            self.assertEqual("json_schema", request["text"]["format"]["type"])
            self.assertTrue(request["text"]["format"]["strict"])
        self.assertEqual("initialinvestigationdecision_v1", observed[0]["text"]["format"]["name"])
        self.assertEqual("investigationdecision_v1", observed[1]["text"]["format"]["name"])


def message(text, phase=None):
    return {"type": "message", "id": "msg_fixture", "role": "assistant", "status": "completed", "phase": phase,
            "content": [{"type": "output_text", "text": text, "annotations": []}]}


def response_fixture(*items, **fields):
    return {"id": "resp_fixture", "object": "response", "created_at": 0, "model": "gpt-5.4-mini",
            "status": "completed", "output": list(items), "tools": [], "tool_choice": "auto", "parallel_tool_calls": False,
            "usage": {"input_tokens": 100, "input_tokens_details": {"cached_tokens": 0, "cache_write_tokens": 0},
                      "output_tokens": 50, "output_tokens_details": {"reasoning_tokens": 8}, "total_tokens": 150},
            **fields}
