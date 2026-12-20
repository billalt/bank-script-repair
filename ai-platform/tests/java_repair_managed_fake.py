"""Exercise one coding dispatch through the real Responses SDK with no network inference."""

import asyncio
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


def fixture_result(envelope, scenario, phase):
    assert envelope["acceptedInvestigation"]["plan"]
    view = envelope["evidenceOverview"]
    runtime = next(item["evidence"] for item in view["collectedEvidence"] if item["kind"] == "RUNTIME")
    files = {row[0]: row[1] for row in view["sourceFiles"]}

    def edit(suffix, marker, replacement, citation=None):
        for excerpt in view["sourceExcerpts"]:
            file = excerpt["file"]
            if not files[file].endswith(suffix):
                continue
            if "visibleLines" in excerpt:
                visible = {line: " " * excerpt["indent"] + value for line, value in excerpt["visibleLines"]}
            else:
                visible = dict(zip(
                    (line for span in excerpt.get("visibleRanges", [excerpt]) for line in range(span["first"], span["last"] + 1)),
                    (line for line in excerpt["excerpt"].split("\n") if line != "… source lines omitted …"),
                    strict=True))
            for number, line in visible.items():
                if marker not in line:
                    continue
                reference = next(ref["evidence"] for ref in excerpt["sourceRefs"]
                                 if ref["first"] <= number <= ref["last"])
                return {"file": file, "first": number, "last": number, "evidence": citation or reference,
                        "lines": replacement}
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
            edit("BankCheck.java", "#confirm-old", ['    static String expected() { return "#confirm-current"; }']),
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
            edits[0]["file"] = next(file for file, path in files.items() if path.endswith("BankScript.java")) \
                if scenario == "sdk" else "f31"
    return {"result": {"decision": "PATCH", "summary": "Apply the verified Java repair.",
                       "evidence": [runtime], "edits": edits}}


async def main():
    assert not os.environ.get("OPENAI_API_KEY")
    api = InvestigationApi(os.environ["INCIDENT_INVESTIGATION_URL"],
                           os.environ["INCIDENT_INVESTIGATION_WORKER_TOKEN"], repair=True)
    scenario, phase = os.environ["C113_TEST_CASE"], os.environ.get("C113_TEST_PHASE")
    calls = 0

    async def respond(request):
        nonlocal calls
        calls += 1
        assert calls == 1 and phase not in {"recover", "legacy-recover"}
        assert str(request.url) == "https://api.openai.com/v1/responses"
        body = json.loads(request.content)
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
            result = fixture_result(json.loads(body["input"]), scenario, phase)
            document = response_fixture(message(json.dumps(result), "final_answer"))
        return httpx.Response(200, json=document)

    with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-managed-test"}):
        provider = OpenAIProvider()
    await provider.client.close()
    provider.client._client = httpx.AsyncClient(transport=httpx.MockTransport(respond), trust_env=False)
    try:
        boundary = InterruptBeforeApplyingDecision(api) if phase == "interrupt" else api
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
