import os
import unittest
from unittest.mock import patch

import httpx

from repair_worker.contracts import Assessment
from repair_worker.provider import OpenAIProvider


class ProviderTest(unittest.IsolatedAsyncioTestCase):
    async def test_requests_are_stateless_tool_free_and_constrained(self):
        observed = []

        async def fake_api(request):
            import json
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
