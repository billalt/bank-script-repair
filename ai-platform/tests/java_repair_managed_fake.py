"""Exercise one coding dispatch through the real Responses SDK with no network inference."""

import asyncio
import hashlib
import json
import os
from unittest.mock import patch

import httpx

from repair_worker.investigation import InvestigationApi, investigate_once
from repair_worker.java_repair import CodingDecision
from repair_worker.provider import OpenAIProvider, strict_json_schema
from test_provider import message, response_fixture


class InterruptedAfterRecord(Exception):
    pass


class InterruptBeforeApplyingDecision:
    def __init__(self, api):
        self.api = api

    async def call(self, action, claim=None, body=None):
        if action == "advance":
            raise InterruptedAfterRecord
        return await self.api.call(action, claim, body)


def fixture_result(envelope, scenario, phase, test_handle=None):
    assert envelope["acceptedInvestigation"]["changes"]
    runtime = next(item["evidence"] for item in envelope["evidence"] if item["kind"] == "RUNTIME")
    files = envelope["sourceFiles"]

    def edit(suffix, marker, replacement, citation=None):
        for excerpt in envelope["sourceRanges"]:
            file = excerpt["file"]
            if not files[file]["path"].endswith(suffix):
                continue
            for number, line in enumerate(excerpt["lines"], start=excerpt["first"]):
                if marker in line:
                    return {"file": file, "first": number, "last": number,
                            "evidence": citation or excerpt["evidence"], "lines": replacement}
        raise AssertionError(f"Required prepared source is absent for {suffix}")

    if scenario == "removed-tool":
        return {"result": {"decision": "NEEDS_MORE_EVIDENCE", "question": "Read more source.",
                           "requests": [{"tool": "READ_SOURCE", "arguments": {"file": "f0", "first": 1, "lineCount": 1}}]}}
    if scenario == "abstain" or scenario == "codingretry" and phase != "retry":
        return {"result": {"decision": "ABSTAIN",
                           "question": "The verified capture does not identify a compatible form control.",
                           "evidence": [runtime]}}
    if scenario == "multi":
        edits = [
            edit("Bank.java", "#account-old", ['    static String input() { return "#account-current"; }']),
            edit("Names.java", "#confirm-old", ['    static String confirm() { return "#confirm-current"; }']),
        ]
    elif scenario == "behavior":
        edits = [edit("Bank.java", "return page == null", [
            "        int total = 0;", "        while (page != null) {",
            "            for (int amount : page) total += amount;",
            "            page = pages.nextPage();", "        }", "        return total;",
        ])]
    else:
        edits = [edit("Bank.java", "#previous-form", ['    static String form() { return "#replacement-form"; }'],
                      "p16" if scenario == "forged" else None)]
        if scenario in {"sdk", "foreign"}:
            edits[0]["file"] = "f7" if scenario == "sdk" else "f31"
        if scenario == "outside-range":
            edits[0]["first"] = edits[0]["last"] = 1
        if scenario == "test-edit":
            assert test_handle is not None
            edits[0]["file"] = test_handle
    return {"result": {"decision": "PATCH", "summary": "Apply the verified Java repair.",
                       "evidence": [runtime], "edits": edits}}


async def main():
    assert not os.environ.get("OPENAI_API_KEY")
    api = InvestigationApi(os.environ["INCIDENT_INVESTIGATION_URL"],
                           os.environ["INCIDENT_INVESTIGATION_WORKER_TOKEN"], repair=True)
    scenario, phase = os.environ["C113_TEST_CASE"], os.environ.get("C113_TEST_PHASE")
    calls = 0
    binding = None
    test_handle = None

    class CaptureReservation:
        async def call(self, action, claim=None, body=None):
            nonlocal binding, test_handle
            if action == "reserve":
                binding = body
            result = await api.call(action, claim, body)
            if action == "claim" and scenario == "test-edit":
                test_handle = next(file["id"] for file in result["repair"]["sourceFiles"]
                                   if file["path"].endswith("/BankCheck.java"))
            return result

    async def respond(request):
        nonlocal calls
        calls += 1
        assert calls == 1 and phase not in {"recover", "legacy-recover"}
        assert str(request.url) == "https://api.openai.com/v1/responses"
        body = json.loads(request.content)
        canonical = json.dumps(body, ensure_ascii=True, sort_keys=True, separators=(",", ":"))
        assert binding["requestDigest"] == hashlib.sha256(canonical.encode("ascii")).hexdigest()
        assert binding["packageDigest"] == json.loads(body["input"])["packageDigest"]
        assert body["model"] == "gpt-6.2-sol" and body["max_output_tokens"] == 1600
        assert body["text"]["format"] == {
            "type": "json_schema", "name": "codingdecision_v1", "strict": True,
            "schema": strict_json_schema(CodingDecision),
        }
        assert body["tools"] == [] and body["store"] is False
        assert {variant["properties"]["decision"]["const"]
                for variant in body["text"]["format"]["schema"]["$defs"].values()
                if "decision" in variant["properties"]} == {"PATCH", "ABSTAIN"}
        if scenario == "truncated":
            document = response_fixture(message('{"result":', "final_answer"), status="incomplete",
                                         incomplete_details={"reason": "max_output_tokens"})
        elif scenario == "provider-retryable":
            return httpx.Response(503, json={"error": {"message": "Synthetic unavailable response"}})
        else:
            result = fixture_result(json.loads(body["input"]), scenario, phase, test_handle)
            document = response_fixture(message(json.dumps(result), "final_answer"))
        return httpx.Response(200, json=document)

    with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-managed-test"}):
        provider = OpenAIProvider()
    await provider.client.close()
    provider.client._client = httpx.AsyncClient(transport=httpx.MockTransport(respond), trust_env=False)
    try:
        boundary = CaptureReservation()
        if phase == "interrupt":
            boundary = InterruptBeforeApplyingDecision(boundary)
        try:
            state = await investigate_once(boundary, provider, repair=True)
        except InterruptedAfterRecord:
            assert phase == "interrupt" and calls == 1
        else:
            assert phase != "interrupt"
            assert state is not None and calls == (0 if phase in {"recover", "legacy-recover"} else 1)
    finally:
        await provider.close()
        await api.close()


if __name__ == "__main__":
    asyncio.run(main())
