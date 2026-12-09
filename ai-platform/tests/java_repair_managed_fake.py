"""Deterministic model for the managed C11.3 synthetic scenarios."""

import asyncio
import json
import os

from repair_worker.investigation import InvestigationApi, investigate_once
from repair_worker.provider import Reply


class InterruptedAfterRecord(Exception):
    pass


class InterruptAfterEdit:
    def __init__(self, api):
        self.api = api
        self.pending_edit = False

    async def call(self, action, claim=None, body=None):
        if action == "advance" and self.pending_edit:
            raise InterruptedAfterRecord
        reply = await self.api.call(action, claim, body)
        if action == "record" and body["action"]["tool"] == "EDIT_SOURCE" and reply is None:
            self.pending_edit = True
        return reply


class FixtureModel:
    def __init__(self, scenario):
        self.scenario = scenario
        self.calls = []

    async def complete(self, model, system, data, schema, output_cap):
        assert model == "gpt-6.2-sol" and output_cap == 1600
        envelope = json.loads(data)
        assert envelope["acceptedInvestigation"]["plan"]
        history = envelope["untrustedEvidence"]
        evidence = [turn["receipt"] for turn in history if turn["receipt"]["status"] == "OK"]
        by_path = {r["data"]["file"]["path"]: r for r in evidence if "file" in r["data"]}
        files = {f["path"]: f["id"] for f in envelope["evidenceOverview"]["sourceFiles"]}
        model_edits = envelope["stagedEdits"]

        def read(path, sdk=False):
            return ("READ_SDK" if sdk else "READ_SOURCE"), {"file": files[path], "first": 1, "lineCount": 20}

        def edit(path, original, replacement):
            receipt = by_path[path]
            line = receipt["data"]["lines"].index(original) + receipt["data"]["range"]["first"]
            return "EDIT_SOURCE", {"file": files[path], "first": line, "last": line,
                                   "evidence": receipt["id"], "lines": replacement}

        def submit(disposition, summary, cited):
            return "SUBMIT_PATCH", {"disposition": disposition, "summary": summary, "evidence": cited}

        bank = "src/main/java/Bank.java"
        names = "src/main/java/Names.java"
        test = "src/test/java/BankCheck.java"
        sdk = "bank-script-api/src/main/java/BankScript.java"
        def as_tool(name):
            return next((turn["receipt"] for turn in history if turn["choice"]["tool"] == name), None)

        capture = as_tool("SNAPSHOT")
        if capture is None:
            tool, args = "SNAPSHOT", {"id": "anchor", "offset": 0}
        elif self.scenario == "abstain":
            assert capture["status"] == "OK" and "replacement-form" not in capture["data"]["sanitizedHtml"]
            if as_tool("OBSERVATIONS") is None:
                tool, args = "OBSERVATIONS", {}
            else:
                tool, args = submit("ABSTAIN", "The available capture does not show the replacement control.",
                                    [capture["id"]])
        elif self.scenario in ("sdk", "foreign"):
            target = sdk if self.scenario == "sdk" else "incident-manager/src/main/java/Foreign.java"
            if target not in by_path:
                tool, args = read(target, sdk=self.scenario == "sdk")
            else:
                tool, args = edit(target, by_path[target]["data"]["lines"][0], ["class Unauthorized {}"])
        elif self.scenario == "multi":
            assert {token["token"] for token in capture["data"]["selectorTokens"]
                    if token["provenance"] == "TRUSTED_LITERAL"} == {"account-current", "confirm-current"}
            assert all(s in capture["data"]["sanitizedHtml"] for s in ("account-current", "confirm-current"))
            if bank not in by_path or by_path[bank]["data"]["total"] > len(by_path[bank]["data"]["lines"]):
                tool, args = read(bank)
            elif not model_edits:
                tool, args = edit(bank, '    static String input() { return "#account-old"; }',
                                  ['    static String input() { return "#account-current"; }'])
            elif names not in by_path:
                tool, args = read(names)
            elif len(model_edits) == 1:
                tool, args = edit(names, '    static String confirm() { return "#confirm-old"; }',
                                  ['    static String confirm() { return "#confirm-current"; }'])
            elif test not in by_path:
                tool, args = read(test)
            elif len(model_edits) == 2:
                tool, args = edit(test, '    static String expected() { return "#confirm-old"; }',
                                  ['    static String expected() { return "#confirm-current"; }'])
            else:
                tool, args = submit("PATCH", "Update both related controls and the confirmation expectation.", [capture["id"]])
        elif self.scenario == "behavior":
            assert "next-page" in capture["data"]["sanitizedHtml"]
            if sdk not in by_path:
                tool, args = read(sdk, sdk=True)
            elif bank not in by_path or len(by_path[bank]["data"]["lines"]) == 1:
                tool, args = read(bank)
            elif not model_edits:
                assert "int[] nextPage()" in by_path[sdk]["data"]["lines"][0]
                tool, args = edit(bank, "        return page == null ? 0 : page[0];", [
                    "        int total = 0;",
                    "        while (page != null) {",
                    "            for (int amount : page) total += amount;",
                    "            page = pages.nextPage();",
                    "        }",
                    "        return total;",
                ])
            else:
                tool, args = submit("PATCH", "Accumulate every row on every page until the SDK signals completion.",
                                    [capture["id"], by_path[sdk]["id"]])
        elif self.scenario == "forged" and envelope.get("decisionCorrection"):
            assert envelope["decisionCorrection"]["code"] == "REPAIR_EDIT_INVALID"
            assert not model_edits
            tool, args = submit("ABSTAIN", "No eligible source receipt was cited by the previous edit.", [capture["id"]])
        elif not model_edits:
            tokens = capture["data"]["selectorTokens"]
            expected = {"TRUSTED_LITERAL", "SANITIZED_ALIAS"} if self.scenario == "selector" else {"UNKNOWN"}
            assert {token["provenance"] for token in tokens} == expected
            assert "replacement-form" in capture["data"]["sanitizedHtml"]
            tool, args = edit(bank, '    static String form() { return "#previous-form"; }',
                              ['    static String form() { return "#replacement-form"; }'])
            if self.scenario == "forged":
                args["evidence"] = "r-e10"
        else:
            tool, args = submit("PATCH", "Use the form identifier confirmed in the verified failure capture.", [capture["id"]])
        self.calls.append(tool)
        return Reply("SUCCESS", json.dumps({"action": {"tool": tool, "arguments": args}}),
                     input_tokens=100, output_tokens=100)


async def main():
    assert not os.environ.get("OPENAI_API_KEY")
    api = InvestigationApi(os.environ["INCIDENT_INVESTIGATION_URL"], os.environ["INCIDENT_INVESTIGATION_WORKER_TOKEN"],
                           repair=True)
    model = FixtureModel(os.environ["C113_TEST_CASE"])
    phase = os.environ.get("C113_TEST_PHASE")
    try:
        if phase == "interrupt":
            try:
                await investigate_once(InterruptAfterEdit(api), model, repair=True)
            except InterruptedAfterRecord:
                assert model.calls == ["SNAPSHOT", "EDIT_SOURCE"]
            else:
                raise AssertionError("Fixture did not interrupt the pending edit")
        else:
            state = await investigate_once(api, model, repair=True)
            if phase == "recover":
                assert model.calls == ["SUBMIT_PATCH"]
            if model.scenario in ("sdk", "foreign"):
                assert state["turns"][-1]["action"]["tool"] in {"READ_SDK", "READ_SOURCE"}
            else:
                assert state["turns"][-1]["action"]["tool"] == "SUBMIT_PATCH"
                assert state["turns"][-1]["receipt"]["status"] == "OK"
    finally:
        await api.close()


if __name__ == "__main__":
    asyncio.run(main())
