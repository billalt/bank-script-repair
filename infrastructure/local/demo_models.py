"""Offline provider for the selector-only Mock Bank demo, using genuine tool receipts."""

import json

from repair_worker.provider import Reply

LOGIN_LOOKUP = "page.locator(V1Selectors.LOGIN_FORM)"


def action(tool, **arguments):
    return Reply("SUCCESS", json.dumps({"action": {"tool": tool, "arguments": arguments}}),
                 input_tokens=0, output_tokens=0)


def unsupported(reason="SCENARIO_UNSUPPORTED"):
    # Keep diagnostics bounded and never log prompts, source, HTML or receipts.
    print(f"offline model fixture unsupported reason={reason}", flush=True)
    return Reply("PROVIDER_FAILED", diagnostic="OFFLINE_SCENARIO_UNSUPPORTED", input_tokens=0, output_tokens=0)


def receipts(history):
    return {turn["choice"]["tool"]: turn["receipt"] for turn in history if turn["receipt"]["status"] == "OK"}


def source_files(overview):
    rows = overview.get("sourceFiles", [])
    fields = overview.get("sourceFileFields")
    if fields:
        return [dict(zip(fields, row, strict=True)) for row in rows]
    return rows


def restore_compacted_history(context, history_key="untrustedToolHistory"):
    """Restore the small receipt view needed by deterministic fixtures after prompt compaction."""
    history = context.get(history_key, [])
    if not history:
        return history
    overview = context.get("evidenceOverview", {})
    files = source_files(overview)
    excerpts = {item.get("evidence"): item for item in overview.get("sourceExcerpts", [])}
    snapshots = {item.get("evidence"): item for item in overview.get("snapshots", [])}
    runs = overview.get("runSignals", [])
    tokens = overview.get("trustedSelectorTokens", [])
    if "choice" in history[0]:
        restored = []
        for turn in history:
            choice = turn.get("choice", {})
            receipt = turn.get("receipt") or {}
            tool, evidence = choice.get("tool"), receipt.get("id")
            data = receipt.get("data") or {}
            source_ranges = receipt.get("sourceRanges", [])
            if tool in ("READ_SOURCE", "READ_SDK") and not isinstance(data.get("lines"), list):
                excerpt = excerpts.get(evidence)
                if excerpt:
                    span = {"file": excerpt.get("file"), "first": excerpt.get("first"),
                            "last": excerpt.get("last")}
                    data = {**data, "file": next((file for file in files if file.get("id") == span["file"]), {}),
                            "range": span, "lines": excerpt.get("excerpt", "").splitlines()}
                    source_ranges = [span]
            if tool == "SNAPSHOT" and not data.get("selectorTokens"):
                snapshot = snapshots.get(evidence, {})
                selector_tokens = [{key: entry[key] for key in ("token", "tag", "attribute", "provenance")}
                                   for entry in tokens if entry.get("evidence") == evidence]
                data = {**data, "selectorTokens": selector_tokens,
                        "sanitizedHtml": "<" + "><".join(snapshot.get("tagSequence", [])) + ">"}
            restored.append({**turn, "receipt": {**receipt, "data": data, "sourceRanges": source_ranges}})
        return restored
    restored = []
    for item in history:
        tool, evidence = item.get("tool"), item.get("evidence")
        status = item.get("status", "OK")
        data = {}
        source_ranges = []
        if tool == "INCIDENT":
            incident = overview.get("incident") or {}
            data = {"classification": incident.get("classification"), "sourceFiles": files}
        elif tool == "RUN_EVIDENCE" and runs:
            signal = runs[-1]
            data = {"events": signal.get("events", []), "failureFrames": signal.get("failureFrames", [])}
        elif tool == "SEARCH_SOURCE":
            data = {"files": files, "hits": overview.get("sourceHits", [])}
        elif tool in ("READ_SOURCE", "READ_SDK"):
            excerpt = excerpts.get(evidence)
            if excerpt:
                span = {"file": excerpt.get("file"), "first": excerpt.get("first"), "last": excerpt.get("last")}
                data = {"file": next((file for file in files if file.get("id") == span["file"]), {}),
                        "range": span, "lines": excerpt.get("excerpt", "").splitlines()}
                source_ranges = [span]
        elif tool == "SNAPSHOT":
            snapshot = snapshots.get(evidence, {})
            selector_tokens = [{key: entry[key] for key in ("token", "tag", "attribute", "provenance")}
                               for entry in tokens if entry.get("evidence") == evidence]
            data = {"selectorTokens": selector_tokens,
                    "sanitizedHtml": "<" + "><".join(snapshot.get("tagSequence", [])) + ">"}
        receipt = {"id": evidence, "status": status, "data": data, "sourceRanges": source_ranges}
        restored.append({"step": item.get("step"),
                         "choice": {"tool": tool, "arguments": item.get("arguments", {})},
                         "receipt": receipt})
    return restored


def require_successful_tools(history):
    for turn in history:
        if turn["receipt"]["status"] != "OK":
            raise RuntimeError("A required tool in the offline demonstration did not succeed")


class InvestigationFixture:
    async def complete(self, model, system, data, schema, output_cap):
        context = json.loads(data)
        history = restore_compacted_history(context)
        try:
            require_successful_tools(history)
        except RuntimeError:
            return unsupported()
        evidence = receipts(history)
        if "INCIDENT" not in evidence:
            return action("INCIDENT")
        if "RUN_EVIDENCE" not in evidence:
            return action("RUN_EVIDENCE", offset=0)
        reads = {turn["receipt"]["sourceRanges"][0]["file"]: turn["receipt"] for turn in history
                 if turn["choice"]["tool"] == "READ_SOURCE"}
        overview = context.get("evidenceOverview", {})
        files = source_files(overview)
        frames = [frame for run in overview.get("runSignals", []) for frame in run["failureFrames"]]
        frame = next((frame for frame in frames if frame["site"] == "SCRIPT_ENTRY"), None)
        if frame:
            entry, = (file["id"] for file in files
                      if file["path"].endswith("/MockBankV1Script.java"))
            if entry not in reads:
                return action("READ_SOURCE", file=entry, first=frame["line"], lineCount=1)
        if "SEARCH_SOURCE" not in evidence:
            return action("SEARCH_SOURCE", text=LOGIN_LOOKUP, offset=0)
        hits = evidence["SEARCH_SOURCE"]["data"].get("hits", [])
        if not hits:
            hits = context.get("evidenceOverview", {}).get("sourceHits", [])
        matching_reads = [read["sourceRanges"][0] for read in reads.values()
                          if read.get("sourceRanges") and any(LOGIN_LOOKUP in line
                          for line in read["data"].get("lines", []))]
        if hits:
            hit = hits[0]
        elif matching_reads:
            hit = matching_reads[0]
        else:
            # Search can legitimately return no snippets when the selector is
            # composed through a constant. Inspect the relevant pinned source
            # file before deciding whether this offline scenario is supported.
            files = source_files(context.get("evidenceOverview", {}))
            if not files:
                files = evidence.get("INCIDENT", {}).get("data", {}).get("sourceFiles", [])
            candidate = next((file for file in files
                              if "login" in file.get("path", "").casefold()
                              and not file.get("sdk", False)
                              and (file.get("id") not in reads or not isinstance(
                                  reads[file["id"]].get("data", {}).get("lines"), list))), None)
            if candidate:
                return action("READ_SOURCE", file=candidate["id"], first=1, lineCount=20)
            return unsupported()
        source = reads.get(hit["file"])
        covers_hit = (source and isinstance(source.get("data", {}).get("lines"), list)
                      and any(span.get("file") == hit["file"]
                              and span.get("first", 0) <= hit["first"]
                              and span.get("last", 0) >= hit["last"]
                              for span in source.get("sourceRanges", [])))
        if not covers_hit:
            return action("READ_SOURCE", file=hit["file"], first=hit["first"],
                          lineCount=min(20, hit["last"] - hit["first"] + 1))
        if "SNAPSHOT" not in evidence:
            return action("SNAPSHOT", id="anchor", offset=0)
        snapshot = evidence["SNAPSHOT"]
        verified_literals = [entry.get("token", "") for entry in snapshot["data"].get("selectorTokens", [])
                             if (entry.get("tag"), entry.get("attribute"), entry.get("provenance")) ==
                             ("form", "id", "TRUSTED_LITERAL")]
        verified_literals.extend(entry["token"] for entry in context.get("evidenceOverview", {}).get(
            "trustedSelectorTokens", []) if entry.get("evidence") == snapshot["id"]
            and (entry.get("tag"), entry.get("attribute"), entry.get("provenance")) ==
            ("form", "id", "TRUSTED_LITERAL") and isinstance(entry.get("token"), str))
        source_lines = source["data"].get("lines", [])
        if (not verified_literals or not isinstance(source_lines, list)
                or not any(LOGIN_LOOKUP in line for line in source_lines)):
            return unsupported()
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
        history = restore_compacted_history(context, "untrustedEvidence")
        try:
            require_successful_tools(history)
        except RuntimeError:
            return unsupported()
        snapshots = [turn["receipt"] for turn in history if turn["choice"]["tool"] == "SNAPSHOT"
                     and turn["receipt"]["id"].startswith("r-") and turn["receipt"]["status"] == "OK"]
        if not snapshots:
            return action("SNAPSHOT", id="anchor", offset=0)
        snapshot = snapshots[-1]
        forms = [entry["token"] for entry in snapshot["data"].get("selectorTokens", [])
                 if (entry.get("tag"), entry.get("attribute"), entry.get("provenance")) ==
                 ("form", "id", "TRUSTED_LITERAL")]
        forms.extend(entry["token"] for entry in context.get("evidenceOverview", {}).get(
            "trustedSelectorTokens", []) if entry.get("evidence") == snapshot["id"]
                     and (entry.get("tag"), entry.get("attribute"), entry.get("provenance")) ==
                     ("form", "id", "TRUSTED_LITERAL") and isinstance(entry.get("token"), str))
        forms = list(dict.fromkeys(forms))
        if len(forms) != 1:
            return unsupported("TRUSTED_SELECTOR_LITERAL_AMBIGUOUS")
        replacement, = forms
        literal_present = bool(replacement)
        source_reads = [turn["receipt"] for turn in history if turn["choice"]["tool"] == "READ_SOURCE"
                        and turn["receipt"]["status"] == "OK"]
        required_source = ("V1Selectors.LOGIN_BUTTON", "V1Selectors.USERNAME", "V1Selectors.PASSWORD")
        staged = context["stagedEdits"]
        staged_files = {edit.get("file") for edit in staged if isinstance(edit, dict)}
        staged_files.update(turn["choice"].get("arguments", {}).get("file") for turn in history
                            if turn["choice"].get("tool") == "EDIT_SOURCE"
                            and turn["receipt"]["status"] == "OK")
        files = source_files(context.get("evidenceOverview", {}))
        source_file = next((file for file in files
                            if file.get("path", "").endswith("/MockBankV1LoginIT.java")), None)
        login_file = next((file for file in files
                           if file.get("path", "").endswith("/MockBankV1Login.java")), None)
        source_edit_present = bool(login_file and login_file["id"] in staged_files)
        if not source_edit_present:
            source = next((receipt for receipt in reversed(source_reads)
                           if isinstance(receipt.get("data", {}).get("lines"), list)
                           and receipt["data"]["lines"]
                           and all(marker in "\n".join(receipt["data"]["lines"])
                                   for marker in required_source)), None)
            if source is None:
                selector_read = next((receipt for receipt in reversed(source_reads)
                                      if login_file and receipt.get("sourceRanges")
                                      and receipt["sourceRanges"][0].get("file") == login_file["id"]), None)
                if not login_file:
                    return unsupported("PINNED_LOGIN_SOURCE_UNAVAILABLE")
                first = selector_read["sourceRanges"][0]["first"] if selector_read else 1
                return action("READ_SOURCE", file=login_file["id"], first=first, lineCount=9)
            original = source["data"].get("lines", [])
            block = "\n".join(original)
            if LOGIN_LOOKUP not in block:
                return unsupported("PINNED_LOGIN_SELECTOR_NOT_PRESENT")
            if not all(marker in block for marker in required_source):
                return unsupported("PINNED_LOGIN_CONTROLS_NOT_INSPECTED")
            if not literal_present:
                return unsupported("TRUSTED_LOGIN_LITERAL_MISSING")
            revised = [
                f'            Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM + ", #{replacement}"), V1Selectors.LOGIN_FORM, Function.identity());',
                '            if (!"post".equalsIgnoreCase(form.getAttribute("method"))',
                '                    || !matchesTarget(form.getAttribute("action"), loginUrl, loginUrl)) {',
                '                throw failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.LOGIN_FORM, LOGIN_PATH);',
                '            }',
                '            Locator submit = reader.read(form.locator("button"), V1Selectors.LOGIN_BUTTON,',
                '                    Function.identity());',
                '            reader.fill(form.locator("input").nth(0), V1Selectors.USERNAME, config.username());',
                '            reader.fill(form.locator("input").nth(1), V1Selectors.PASSWORD, config.password());',
            ]
            span = source["sourceRanges"][0]
            return action("EDIT_SOURCE", **span, evidence=source["id"], lines=revised)
        if not source_file:
            return unsupported("PINNED_TEST_NOT_IN_INVENTORY")
        test_reads = [receipt for receipt in source_reads if source_file and
                      receipt.get("data", {}).get("file", {}).get("id") == source_file.get("id")]
        test_edit_present = source_file and source_file["id"] in staged_files
        if source_file and not test_edit_present:
            test_search = next((turn for turn in reversed(history) if turn["choice"]["tool"] == "SEARCH_SOURCE"
                                and turn["choice"].get("arguments", {}).get("text") ==
                                "v2ReportsMissingV1LoginForm" and turn["receipt"]["status"] == "OK"), None)
            if not test_search:
                return action("SEARCH_SOURCE", text="v2ReportsMissingV1LoginForm", offset=0)
            hits = test_search["receipt"].get("data", {}).get("hits", [])
            if not hits:
                hits = context.get("evidenceOverview", {}).get("sourceHits", [])
            hit = next((item for item in hits if item.get("file") == source_file["id"]), None)
            if not hit:
                return unsupported("TEST_EXPECTATION_SEARCH_MISSING")
            if not test_reads:
                return action("READ_SOURCE", file=source_file["id"], first=hit["first"], lineCount=8)
            test_read = test_reads[-1]
            lines = test_read.get("data", {}).get("lines", [])
            contract = "\n".join(lines) if isinstance(lines, list) else ""
            if not all(marker in contract for marker in
                       ("v2ReportsMissingV1LoginForm", 'setLayout("v2")', "assertFailure(",
                        "FailureReason.SELECTOR_MISMATCH", "#loginForm")):
                return unsupported("TEST_EXPECTATION_CONTRACT_MISMATCH")
            revised = [
                "    void v2SupportsVerifiedReplacementLoginForm() throws Exception {",
                '        setLayout("v2");',
                "",
                "        try (AuthenticatedSession session = login.login(config(DEMO_PASSWORD))) {",
                '            assertEquals(baseUri.resolve("/accounts"), URI.create(session.page().url()));',
                "        }",
                "    }",
            ]
            span = test_read["sourceRanges"][0]
            return action("EDIT_SOURCE", **span, evidence=test_read["id"], lines=revised)
        source_evidence = next((receipt for receipt in reversed(source_reads) if login_file and receipt.get("sourceRanges")
                                and receipt["sourceRanges"][0].get("file") == login_file["id"]), None)
        if not source_evidence:
            return unsupported("PINNED_LOGIN_SOURCE_RECEIPT_MISSING")
        return action("SUBMIT_PATCH", disposition="PATCH",
                      summary="Use the verified replacement login form and align its pinned integration expectation.",
                      evidence=[snapshot["id"], source_evidence["id"], *([test_reads[-1]["id"]] if test_reads else [])])
