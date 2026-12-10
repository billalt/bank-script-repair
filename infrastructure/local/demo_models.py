"""Offline provider for the selector-only Mock Bank demo, using genuine tool receipts."""

import json

from repair_worker.provider import Reply

LOGIN_LOOKUP = "page.locator(V1Selectors.LOGIN_FORM)"


def action(tool, **arguments):
    return Reply("SUCCESS", json.dumps({"action": {"tool": tool, "arguments": arguments}}),
                 input_tokens=0, output_tokens=0)


def receipts(history):
    return {turn["choice"]["tool"]: turn["receipt"] for turn in history if turn["receipt"]["status"] == "OK"}


def require_successful_tools(history):
    for turn in history:
        if turn["receipt"]["status"] != "OK":
            raise RuntimeError("A required tool in the offline demonstration did not succeed")


class InvestigationFixture:
    async def complete(self, model, system, data, schema, output_cap):
        context = json.loads(data)
        history = context["untrustedToolHistory"]
        require_successful_tools(history)
        evidence = receipts(history)
        if "INCIDENT" not in evidence:
            return action("INCIDENT")
        if "RUN_EVIDENCE" not in evidence:
            return action("RUN_EVIDENCE", offset=0)
        reads = {turn["receipt"]["sourceRanges"][0]["file"]: turn["receipt"] for turn in history
                 if turn["choice"]["tool"] == "READ_SOURCE"}
        overview = context.get("evidenceOverview", {})
        frames = [frame for run in overview.get("runSignals", []) for frame in run["failureFrames"]]
        frame = next((frame for frame in frames if frame["site"] == "SCRIPT_ENTRY"), None)
        if frame:
            entry, = (file["id"] for file in overview["sourceFiles"]
                      if file["path"].endswith("/MockBankV1Script.java"))
            if entry not in reads:
                return action("READ_SOURCE", file=entry, first=frame["line"], lineCount=1)
        if "SEARCH_SOURCE" not in evidence:
            return action("SEARCH_SOURCE", text=LOGIN_LOOKUP, offset=0)
        hit, = evidence["SEARCH_SOURCE"]["data"].get("hits", []) or [read["sourceRanges"][0] for read in reads.values()
                   if any(LOGIN_LOOKUP in line for line in read["data"].get("lines", []))]
        if hit["file"] not in reads:
            return action("READ_SOURCE", file=hit["file"], first=hit["first"], lineCount=1)
        if "SNAPSHOT" not in evidence:
            return action("SNAPSHOT", id="anchor", offset=0)
        snapshot = evidence["SNAPSHOT"]
        source = reads[hit["file"]]
        if "<form id=\"validationLogin\"" not in snapshot["data"].get("sanitizedHtml", "") or not any(
                LOGIN_LOOKUP in line for line in source["data"].get("lines", [])):
            raise RuntimeError("The demo receipts do not establish the synthetic selector failure")
        ref = {"evidence": source["id"], **source["sourceRanges"][0]}
        observed = [snapshot["id"], source["id"]]
        return action("SUBMIT_FINDINGS", disposition="FINDINGS",
                      facts=[{"statement": "The captured login form has a new identifier.", "evidence": observed}],
                      hypotheses=[{"cause": "The script still selects the previous login form identifier.",
                                   "impact": "The login lookup fails before submitting the form.",
                                   "evidence": observed, "counterEvidence": [], "source": [ref]}],
                      unresolved=[],
                      plan=[{"change": "Support the verified new login form and preserve the original layout.",
                             "test": "Run both layouts and verify account, transaction and authentication results.",
                             "source": [ref]}])


class RepairFixture:
    async def complete(self, model, system, data, schema, output_cap):
        context = json.loads(data)
        history = context["untrustedEvidence"]
        require_successful_tools(history)
        snapshots = [turn["receipt"] for turn in history if turn["choice"]["tool"] == "SNAPSHOT"
                     and turn["receipt"]["id"].startswith("r-") and turn["receipt"]["status"] == "OK"]
        if not snapshots:
            return action("SNAPSHOT", id="anchor", offset=0)
        snapshot = snapshots[-1]
        forms = [entry["token"] for entry in snapshot["data"]["selectorTokens"]
                 if (entry["tag"], entry["attribute"], entry["provenance"]) == ("form", "id", "TRUSTED_LITERAL")]
        replacement, = forms
        source = receipts(history)["READ_SOURCE"]
        if not context["stagedEdits"]:
            original, = source["data"]["lines"]
            if LOGIN_LOOKUP not in original or replacement != "validationLogin":
                raise RuntimeError("The demo repair did not receive the expected verified source and literal")
            edit = original.replace(LOGIN_LOOKUP, f'page.locator(V1Selectors.LOGIN_FORM + ", #{replacement}")')
            return action("EDIT_SOURCE", **source["sourceRanges"][0], evidence=source["id"], lines=[edit])
        return action("SUBMIT_PATCH", disposition="PATCH",
                      summary="Accept the verified replacement login form while preserving the previous selector.",
                      evidence=[snapshot["id"], source["id"]])
