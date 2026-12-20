"""Deterministic model for the managed C11.3 synthetic scenarios."""

import asyncio
import json
import os
from unittest.mock import patch

import httpx

from repair_worker.investigation import InvestigationApi, investigate_once
from repair_worker.provider import OpenAIProvider, Reply, strict_json_schema
from repair_worker.java_repair import CodingDecision
from test_provider import message, response_fixture


class InterruptedAfterRecord(Exception):
    pass


class InterruptAfterEdit:
    def __init__(self, api):
        self.api = api
        self.pending_action = False

    async def call(self, action, claim=None, body=None):
        if action == "advance" and self.pending_action:
            raise InterruptedAfterRecord
        reply = await self.api.call(action, claim, body)
        recorded_action = body.get("action") if isinstance(body, dict) else None
        if (action == "record" and isinstance(recorded_action, dict)
                and recorded_action.get("tool") == "REQUEST_REPAIR_EVIDENCE" and reply is None):
            self.pending_action = True
        return reply


class InterruptAfterCommit:
    def __init__(self, api):
        self.api = api

    async def call(self, action, claim=None, body=None):
        result = await self.api.call(action, claim, body)
        if action == "advance":
            assert len(json.dumps(result, separators=(",", ":")).encode()) > 8192
            raise InterruptedAfterRecord
        return result


class AssertRestoredReceipt:
    def __init__(self, api):
        self.api = api

    async def call(self, action, claim=None, body=None):
        if action == "advance" and claim["lastStep"] == 1:
            raise AssertionError("The graph executed a completed tool")
        return await self.api.call(action, claim, body)


class FixtureModel:
    def __init__(self, scenario):
        self.scenario = scenario
        self.calls = []

    async def complete(self, model, system, data, schema, output_cap):
        assert model == "gpt-6.2-sol" and output_cap == 1600
        envelope = json.loads(data)
        assert envelope["acceptedInvestigation"]["plan"]
        print(f"fixture dispatch scenario={self.scenario} turn={len(self.calls) + 1}", flush=True)
        evidence_view = envelope["evidenceOverview"]
        packet = evidence_view["collectedEvidence"]
        history = envelope["untrustedEvidence"]
        runtime = next(item for item in packet if item.get("kind") == "RUNTIME" and item.get("status") == "OK")
        snapshot = next((item for item in packet if item.get("kind") == "SNAPSHOT" and item.get("status") == "OK"), None)
        files = evidence_view["sourceFileFields"]
        inventory = [dict(zip(files, row, strict=True)) for row in evidence_view["sourceFiles"]]

        def source_items():
            found = []
            for item in packet:
                if item.get("kind") == "SOURCE" and item.get("status") == "OK":
                    found.append({"file": item["file"], "first": item["first"], "last": item["last"],
                                  "evidence": item["evidence"], "lines": item.get("lines", []),
                                  "path": next((f["path"] for f in inventory if f["id"] == item["file"]), "")})
            for excerpt in evidence_view.get("sourceExcerpts", []):
                refs = excerpt.get("sourceRefs", [])
                if not refs:
                    continue
                reference = refs[0]
                first, last = reference.get("first"), reference.get("last")
                lines = excerpt.get("excerpt", "").splitlines()
                if (isinstance(first, int) and isinstance(last, int) and len(lines) == last - first + 1):
                    found.append({"file": excerpt["file"], "first": first, "last": last,
                                  "evidence": reference["evidence"], "lines": lines,
                                  "path": next((f["path"] for f in inventory if f["id"] == excerpt["file"]), "")})
            return found

        def evidence_ids():
            return list(dict.fromkeys([runtime["evidence"]] + ([snapshot["evidence"]] if snapshot else [])))

        def patch(edits, summary="Apply the verified, evidence-backed Java change."):
            response = {"result": {"decision": "PATCH", "summary": summary,
                        "evidence": evidence_ids(), "edits": edits}}
            self.calls.append("PATCH")
            return Reply("SUCCESS", json.dumps(response), input_tokens=200, output_tokens=80)

        def needs(requests, question="Retrieve only the missing authorized evidence."):
            response = {"result": {"decision": "NEEDS_MORE_EVIDENCE", "question": question,
                                    "requests": requests}}
            self.calls.append("NEEDS_MORE_EVIDENCE")
            return Reply("SUCCESS", json.dumps(response), input_tokens=200, output_tokens=60)

        def abstain(question):
            response = {"result": {"decision": "ABSTAIN", "question": question,
                                    "evidence": [runtime["evidence"]]}}
            self.calls.append("ABSTAIN")
            return Reply("SUCCESS", json.dumps(response), input_tokens=200, output_tokens=50)

        def make_edit(source, marker, replacement, evidence=None):
            index = next(i for i, line in enumerate(source["lines"]) if marker in line)
            return {"file": source["file"], "first": source["first"] + index, "last": source["first"] + index,
                    "evidence": evidence or source["evidence"], "lines": [replacement]}

        collected = source_items()
        if self.scenario == "invalidretry":
            correction = envelope.get("decisionCorrection", {})
            if not self.calls:
                return needs([{"tool": "READ_SOURCE", "arguments": {"file": "f8", "first": 65535, "lineCount": 2}}])
            if len(self.calls) == 1:
                assert correction["code"] == "REPAIR_EVIDENCE_ARGUMENT_INVALID", correction
                assert correction["remainingAttempts"] == 2 and "lineCount" in correction["guidance"]
                sdk = next(file for file in inventory if file["sdk"])
                return needs([{"tool": "READ_SOURCE", "arguments": {"file": "f8", "first": 1, "lineCount": 1}},
                              {"tool": "READ_SDK", "arguments": {"file": sdk["id"], "first": 1, "lineCount": 1}},
                              {"tool": "RESOLVE_SOURCE", "arguments": {"symbol": "Bank", "fromFile": "f8"}}])
            if len(self.calls) == 2:
                self.calls.append("TRUNCATED")
                return Reply("INVALID_OUTPUT", diagnostic="OUTPUT_TOKEN_LIMIT", output_tokens=output_cap)
            if len(self.calls) == 3:
                assert correction["code"] == "OUTPUT_TOKEN_LIMIT" and correction["remainingAttempts"] == 2, correction
                # Shape-valid JSON with whitespace-only search text is rejected by Java.
                return needs([{"tool": "SEARCH_SOURCE", "arguments": {"text": " ", "offset": 0}}])
            if len(self.calls) == 4:
                assert correction["code"] == "REPAIR_EVIDENCE_ARGUMENT_INVALID", correction
                assert correction["remainingAttempts"] == 1
                return needs([{"tool": "SEARCH_SOURCE", "arguments": {"text": "class Bank", "offset": 0}},
                              {"tool": "SNAPSHOT", "arguments": {"id": "anchor", "offset": 0}},
                              {"tool": "COMPARE", "arguments": {}}])
        if self.scenario == "transport":
            if os.environ.get("C113_TEST_PHASE") == "lose-committed-response":
                return needs([{"tool": "SNAPSHOT", "arguments": {"id": "anchor", "offset": offset}}
                              for offset in (0, 1, 2)])
            assert envelope["remainingModelTurns"] == 9
        if self.scenario == "batch" and not any(turn.get("tool") == "SEARCH_SOURCE" for turn in history):
            sdk = next(file for file in inventory if file.get("path", "").endswith("BankScript.java"))
            return needs([{"tool": "READ_SDK", "arguments": {"file": sdk["id"], "first": 1, "lineCount": 1}},
                          {"tool": "SEARCH_SOURCE", "arguments": {"text": "form", "offset": 0}}],
                         "Verify the SDK contract and search related pinned source.")
        if self.scenario == "batchretry":
            assert envelope.get("decisionCorrection", {}).get("code") != "REPAIR_DUPLICATE_REQUEST", \
                "A failed child read must remain eligible for an identical bounded retry."
            # Exercise the same unavailable lookup twice. The managed test
            # asserts that both child receipts are durably MISSING and were not
            # rejected as duplicate successful reads.
            if len(self.calls) < 2:
                return needs([{"tool": "READ_SOURCE", "arguments": {"file": "f0", "first": 65535, "lineCount": 1}}],
                             "Retry the same bounded lookup because it was unavailable.")
            return abstain("The requested source file is absent from the pinned authorized inventory.")
        if self.scenario == "codingretry" and os.environ.get("C113_TEST_PHASE") != "retry":
            return abstain("This attempt is intentionally insufficient.")
        if self.scenario == "abstain":
            if snapshot is not None:
                assert not snapshot.get("selectorTokens")
                return abstain("The verified evidence does not identify a compatible replacement control.")
            return needs([{"tool": "SNAPSHOT", "arguments": {"id": "anchor", "offset": 0}}])
        if self.scenario == "selector" and os.environ.get("C113_TEST_PHASE") == "interrupt":
            return needs([{"tool": "COMPARE", "arguments": {}}], "Checkpoint a baseline comparison before patching.")
        if self.scenario in {"selector", "compact", "codingretry", "batch", "invalidretry", "transport"}:
            source = next(item for item in collected if any("#previous-form" in line for line in item["lines"]))
            if source["path"].startswith("bank-scripts/"):
                pass
            else:
                source["path"] = next((f["path"] for f in inventory if f["id"] == source["file"]), "")
            token = next((token for token in (snapshot or {}).get("selectorTokens", [])
                          if token.get("provenance") == "TRUSTED_LITERAL" and token.get("tag") == "form"
                          and token.get("attribute") == "id"), None)
            replacement = "#" + token["token"] if token else "#replacement-form"
            return patch([make_edit(source, "#previous-form", source["lines"][next(
                i for i, line in enumerate(source["lines"]) if "#previous-form" in line)].replace(
                    "#previous-form", replacement))], "Use the current trusted form literal.")
        if self.scenario == "multi":
            expected = {token.get("token") for token in (snapshot or {}).get("selectorTokens", [])
                        if token.get("provenance") == "TRUSTED_LITERAL"}
            assert {"account-current", "confirm-current"}.issubset(expected)
            targets = (("Bank.java", "#account-old", '    static String input() { return "#account-current"; }'),
                       ("Names.java", "#confirm-old", '    static String confirm() { return "#confirm-current"; }'),
                       ("BankCheck.java", "#confirm-old", '    static String expected() { return "#confirm-current"; }'))
            edits = []
            missing = []
            for suffix, marker, replacement in targets:
                source = next((item for item in collected if item["path"].endswith(suffix)
                               and any(marker in line for line in item["lines"])), None)
                if source is None:
                    source = next((item for item in collected if item["path"].endswith(suffix)), None)
                if source is not None and any(marker in line for line in source["lines"]):
                    edits.append(make_edit(source, marker, replacement))
                else:
                    selected = next((file for file in inventory if file["path"].endswith(suffix)), None)
                    if selected:
                        missing.append({"tool": "READ_SOURCE", "arguments": {
                            "file": selected["id"], "first": 1, "lineCount": 20}})
            if missing:
                return needs(missing, "Inspect the affected callers and their related test expectation.")
            assert len(edits) == 3, "verified source or related test evidence is incomplete"
            return patch(edits, "Update the related controls and justified test expectation.")
        if self.scenario == "behavior":
            source = next((item for item in collected if any("return page == null ? 0 : page[0];" in line
                                                             for line in item["lines"])), None)
            if source is None:
                bank = next(file for file in inventory if file["path"].endswith("/Bank.java"))
                return needs([{"tool": "READ_SOURCE", "arguments": {"file": bank["id"], "first": 1, "lineCount": 20}}])
            index = next(i for i, line in enumerate(source["lines"])
                         if "return page == null ? 0 : page[0];" in line)
            return patch([{"file": source["file"], "first": source["first"] + index,
                           "last": source["first"] + index, "evidence": source["evidence"],
                           "lines": ["        int total = 0;", "        while (page != null) {",
                                     "            for (int amount : page) total += amount;",
                                     "            page = pages.nextPage();", "        }", "        return total;"]}],
                         "Accumulate every row across pages until the SDK signals completion.")
        if self.scenario in {"sdk", "foreign"}:
            if self.scenario == "foreign":
                target = next((item for item in collected if item["path"].endswith("/Bank.java")), collected[0])
                return patch([{"file": "f7", "first": 1, "last": 1, "evidence": target["evidence"],
                               "lines": ["class Unauthorized {}"]}], "Attempt an out-of-scope edit for rejection.")
            sdk = next((item for item in collected if item.get("path", "").endswith("BankScript.java")), None)
            if sdk is None:
                file = next(item for item in inventory if item["path"].endswith("BankScript.java"))
                return needs([{"tool": "READ_SDK", "arguments": {"file": file["id"], "first": 1, "lineCount": 1}}])
            return patch([{"file": sdk["file"], "first": sdk["first"], "last": sdk["first"],
                           "evidence": sdk["evidence"], "lines": ["class Unauthorized {}"]}],
                         "Attempt an SDK edit for permission rejection.")
        if self.scenario == "forged" and envelope.get("decisionCorrection"):
            assert envelope["decisionCorrection"]["code"] == "REPAIR_EDIT_INVALID"
            return abstain("No verified source receipt supports the rejected edit.")
        if self.scenario == "forged":
            source = next(item for item in collected if item["path"].endswith("Bank.java"))
            edit = make_edit(source, "#previous-form", '    static String form() { return "#replacement-form"; }', "r-e10")
            return patch([edit], "This edit deliberately cites a nonexistent receipt for the negative test.")
        raise AssertionError(f"No deterministic fixture exists for scenario {self.scenario}")


def responses_transport(model):
    async def respond(request):
        assert str(request.url) == "https://api.openai.com/v1/responses"
        body = json.loads(request.content)
        assert body["text"]["format"] == {
            "type": "json_schema", "name": "codingdecision_v1", "strict": True,
            "schema": strict_json_schema(CodingDecision),
        }
        assert body["tools"] == [] and body["store"] is False
        reply = await model.complete(body["model"], body["instructions"], body["input"],
                                     CodingDecision, body["max_output_tokens"])
        if reply.diagnostic == "OUTPUT_TOKEN_LIMIT":
            document = response_fixture(message('{"result":', "final_answer"), status="incomplete",
                                         incomplete_details={"reason": "max_output_tokens"})
            document["usage"]["output_tokens"] = reply.output_tokens
            document["usage"]["total_tokens"] = document["usage"]["input_tokens"] + reply.output_tokens
        else:
            document = response_fixture(message(reply.text, "final_answer"))
        return httpx.Response(200, json=document)

    return httpx.MockTransport(respond)


async def main():
    assert not os.environ.get("OPENAI_API_KEY")
    api = InvestigationApi(os.environ["INCIDENT_INVESTIGATION_URL"], os.environ["INCIDENT_INVESTIGATION_WORKER_TOKEN"],
                           repair=True)
    model = FixtureModel(os.environ["C113_TEST_CASE"])
    phase = os.environ.get("C113_TEST_PHASE")
    # Use the actual SDK response parser and disable the fixture-only legacy decision adapter.
    with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic-managed-test"}):
        provider = OpenAIProvider()
    await provider.client.close()
    provider.client._client = httpx.AsyncClient(transport=responses_transport(model), trust_env=False)
    os.environ["AI_EXECUTION_MODE"] = "live"
    try:
        if phase in {"interrupt", "lose-committed-response"}:
            try:
                boundary = InterruptAfterEdit(api) if phase == "interrupt" else InterruptAfterCommit(api)
                await investigate_once(boundary, provider, repair=True)
            except InterruptedAfterRecord:
                assert model.calls == ["NEEDS_MORE_EVIDENCE"]
            else:
                raise AssertionError("Fixture did not interrupt after the durable evidence batch")
        else:
            boundary = AssertRestoredReceipt(api) if model.scenario == "transport" else api
            state = await investigate_once(boundary, provider, repair=True)
            if model.scenario == "invalidretry":
                assert model.calls == ["NEEDS_MORE_EVIDENCE", "NEEDS_MORE_EVIDENCE", "TRUNCATED",
                                       "NEEDS_MORE_EVIDENCE", "NEEDS_MORE_EVIDENCE", "PATCH"], model.calls
            if model.scenario == "compact":
                assert model.calls == ["PATCH"]
            if model.scenario == "batch":
                assert model.calls == ["NEEDS_MORE_EVIDENCE", "PATCH"]
            if model.scenario == "batchretry":
                assert model.calls == ["NEEDS_MORE_EVIDENCE", "NEEDS_MORE_EVIDENCE", "ABSTAIN"], model.calls
            if model.scenario == "codingretry" and phase is None:
                assert model.calls == ["ABSTAIN"]
            if phase == "recover":
                assert model.calls == ["PATCH"]
            if model.scenario == "sdk":
                assert state["turns"][-1]["action"]["tool"] == "REQUEST_REPAIR_EVIDENCE"
                assert state["turns"][-1]["receipt"]["status"] == "OK"
            elif model.scenario == "foreign":
                assert state["turns"] == []
            else:
                assert state["turns"][-1]["action"]["tool"] == "SUBMIT_PATCH"
                assert state["turns"][-1]["receipt"]["status"] == "OK"
    finally:
        await provider.close()
        await api.close()


if __name__ == "__main__":
    asyncio.run(main())
