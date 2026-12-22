"""Offline provider for the selector-only Mock Bank demo, using genuine tool receipts."""

import json
import hashlib
import re
import traceback

from repair_worker.provider import Reply

LOGIN_LOOKUP = "page.locator(V1Selectors.LOGIN_FORM)"


def action(tool, **arguments):
    return Reply("SUCCESS", json.dumps({"action": {"tool": tool, "arguments": arguments}}),
                 input_tokens=0, output_tokens=0)


def unsupported(reason="SCENARIO_UNSUPPORTED"):
    # Keep diagnostics bounded and never log prompts, source, HTML or receipts.
    print(f"offline model fixture unsupported reason={reason}", flush=True)
    return Reply("PROVIDER_FAILED", diagnostic="OFFLINE_SCENARIO_UNSUPPORTED", input_tokens=0, output_tokens=0)


def recall_action(evidence, reason):
    # Safe local trace: identify repeated recall targets without logging source,
    # HTML, prompts, or full receipt IDs.
    fingerprint = hashlib.sha256(str(evidence).encode()).hexdigest()[:10]
    print(f"offline evidence recall reason={reason} ref={fingerprint}", flush=True)
    return action("RECALL_EVIDENCE", evidence=evidence)


def receipts(history):
    return {turn["choice"]["tool"]: turn["receipt"] for turn in history if turn["receipt"]["status"] == "OK"}


def source_files(overview):
    rows = overview.get("sourceFiles", [])
    fields = overview.get("sourceFileFields")
    if fields:
        return [dict(zip(fields, row, strict=True)) for row in rows]
    return rows


def visible_source_lines(excerpt):
    """Map only explicitly visible excerpt lines to their pinned source numbers."""
    if "visibleLines" in excerpt:
        indent = " " * excerpt.get("indent", 0)
        return {number: indent + line if line else line for number, line in excerpt["visibleLines"]}
    marker = "… source lines omitted …"
    text_lines = [line for line in excerpt.get("excerpt", "").splitlines() if line != marker]
    visible = excerpt.get("visibleRanges")
    if visible is None:
        visible = [{"first": excerpt.get("first"), "last": excerpt.get("last")}]
    numbers = [line for span in visible if type(span.get("first")) is int and type(span.get("last")) is int
               for line in range(span["first"], span["last"] + 1)]
    return dict(zip(numbers, text_lines, strict=False))


def include_visible_collector_sources(context, restored):
    """Restore only collector source lines that are actually visible to the model."""
    overview = context.get("evidenceOverview", {})
    existing = {turn.get("receipt", {}).get("id"): turn for turn in restored}
    files = {item.get("id"): item for item in source_files(overview) if isinstance(item, dict)}
    # Coding prompts carry the same verified collector projection as the
    # investigation prompt. Reconstitute it as citation-bearing read evidence
    # for deterministic fixtures; do not invent lines that were not allocated.
    provenance = overview.get("collectedEvidenceProvenance", {})
    identities = provenance.get("sourceFiles", {}) if isinstance(provenance, dict) else {}
    for item in overview.get("collectedEvidence", []):
        if (not isinstance(item, dict) or item.get("kind") != "SOURCE" or item.get("status") != "OK"
                or not isinstance(item.get("evidence"), str) or not isinstance(item.get("lines"), list)):
            continue
        evidence = item["evidence"]
        file_id = item.get("file")
        first, last = item.get("first"), item.get("last")
        if not isinstance(file_id, str) or type(first) is not int or type(last) is not int or last < first:
            continue
        span = {"file": file_id, "first": first, "last": last}
        file = identities.get(file_id, files.get(file_id, {"id": file_id}))
        turn = existing.get(evidence)
        if turn is None:
            turn = {"step": 0, "choice": {"tool": "READ_SOURCE", "arguments": {
                        "file": file_id, "first": first, "lineCount": last - first + 1}},
                    "receipt": {"id": evidence, "status": "OK", "sourceRanges": [span],
                                "data": {"file": file, "range": span, "role": item.get("role"),
                                         "lines": item["lines"]}}}
            restored.append(turn)
            existing[evidence] = turn
    for excerpt in overview.get("sourceExcerpts", []):
        if not isinstance(excerpt, dict):
            continue
        visible = visible_source_lines(excerpt)
        file_id = excerpt.get("file")
        file = files.get(file_id, {"id": file_id, "path": "", "digest": excerpt.get("digest")})
        for reference in excerpt.get("sourceRefs", []):
            evidence = reference.get("evidence")
            if not isinstance(evidence, str):
                continue
            first, last = reference.get("first"), reference.get("last")
            if type(first) is not int or type(last) is not int:
                continue
            numbers = [number for number in sorted(visible) if first <= number <= last]
            if not numbers:
                continue
            chunk = [numbers[0]]
            chunks = []
            for number in numbers[1:]:
                if number != chunk[-1] + 1:
                    chunks.append(chunk)
                    chunk = []
                chunk.append(number)
            chunks.append(chunk)
            for chunk in chunks:
                span = {"file": file_id, "first": chunk[0], "last": chunk[-1]}
                data = {"file": file, "range": span, "role": excerpt.get("role"),
                        "lines": [visible[number] for number in chunk]}
                turn = existing.get(evidence)
                if turn is None:
                    turn = {"step": 0, "choice": {"tool": "READ_SOURCE", "arguments": {
                                "file": file_id, "first": chunk[0], "lineCount": len(chunk)}},
                            "receipt": {"id": evidence, "status": "OK", "sourceRanges": [span], "data": data}}
                    restored.append(turn)
                    existing[evidence] = turn
                elif (turn.get("choice", {}).get("tool") == "READ_SOURCE"
                      and not isinstance(turn.get("receipt", {}).get("data", {}).get("lines"), list)):
                    # The action identity survived compaction but the source
                    # lines did not. Restore only lines and ranges visible in
                    # the actual allocated excerpt.
                    turn["receipt"].update({"status": "OK", "sourceRanges": [span], "data": data})
    return restored


def evidence_key(value):
    return value.removeprefix("r-") if isinstance(value, str) else value


def complete_source_span(receipt, lines):
    """Return a single fully evidenced edit span, merging adjacent citation lines."""
    ranges = receipt.get("sourceRanges", [])
    if not isinstance(lines, list) or not lines or not ranges:
        return None
    files = {span.get("file") for span in ranges if isinstance(span, dict)}
    if len(files) != 1 or len(ranges) != len([span for span in ranges if isinstance(span, dict)]):
        return None
    ordered = sorted(ranges, key=lambda span: (span.get("first", 0), span.get("last", 0)))
    first, last = ordered[0].get("first"), ordered[0].get("last")
    if type(first) is not int or type(last) is not int or last < first:
        return None
    for span in ordered[1:]:
        next_first, next_last = span.get("first"), span.get("last")
        if type(next_first) is not int or type(next_last) is not int or next_last < next_first:
            return None
        if next_first > last + 1:
            return None
        last = max(last, next_last)
    if last - first + 1 != len(lines):
        return None
    return {"file": next(iter(files)), "first": first, "last": last}


def restore_compacted_history(context, history_key="untrustedToolHistory"):
    """Restore the small receipt view needed by deterministic fixtures after prompt compaction."""
    history = context.get(history_key, [])
    if not history:
        history = []
    overview = context.get("evidenceOverview", {})
    files = source_files(overview)
    excerpts = {}
    for excerpt in overview.get("sourceExcerpts", []):
        refs = excerpt.get("sourceRefs", [{"evidence": excerpt.get("evidence"),
                                            "first": excerpt.get("first"), "last": excerpt.get("last")}])
        for ref in refs:
            excerpts[evidence_key(ref.get("evidence"))] = (excerpt, ref)
    snapshots = {evidence: item for item in overview.get("snapshots", [])
                 for evidence in [evidence_key(item.get("evidence")),
                                  *(evidence_key(alias) for alias in item.get("alsoReturnedBy", []))]}
    recalled = {evidence_key(item.get("evidence")): item for item in overview.get("recalledEvidence", [])
                if isinstance(item, dict) and isinstance(item.get("evidence"), str)}
    runs = overview.get("runSignals", [])
    tokens = overview.get("trustedSelectorTokens", [])
    if history and "choice" in history[0]:
        restored = []
        for turn in history:
            choice = turn.get("choice", {})
            receipt = turn.get("receipt") or {}
            tool, evidence = choice.get("tool"), receipt.get("id")
            data = receipt.get("data") or {}
            source_ranges = receipt.get("sourceRanges", [])
            recalled_item = recalled.get(evidence_key(evidence))
            run = next((item for item in runs if item.get("evidence") == evidence), None)
            comparison = next((item for item in overview.get("comparisons", [])
                               if item.get("evidence") == evidence), None)
            if tool == "INCIDENT":
                incident = overview.get("incident") or {}
                data = {"classification": incident.get("classification"), "sourceFiles": files,
                        "baselineStatus": incident.get("baselineStatus")}
            elif tool == "RUN_EVIDENCE" and run:
                data = {"events": run.get("events", []), "failureFrames": run.get("failureFrames", [])}
            elif tool == "SEARCH_SOURCE":
                recalled_data = recalled_item.get("data", {}) if recalled_item else {}
                if data.get("hits"):
                    data = {**data, "files": data.get("files", files)}
                elif isinstance(recalled_data.get("hits"), list):
                    data = recalled_data
                elif isinstance(data.get("hits"), list):
                    data = {**data, "files": data.get("files", files)}
                else:
                    data = {"files": files, "hits": overview.get("sourceHits", [])}
            elif tool == "COMPARE" and comparison:
                data = {key: comparison[key] for key in ("exactEqual", "normalized") if key in comparison}
            if (tool in ("READ_SOURCE", "READ_SDK") and recalled_item
                    and recalled_item.get("tool") in ("READ_SOURCE", "READ_SDK")
                    and isinstance(recalled_item.get("data", {}).get("lines"), list)):
                # A durable recall supersedes the clipped context projection,
                # including its narrower citation ranges.
                data = recalled_item["data"]
                source_ranges = recalled_item.get("sourceRanges", source_ranges)
            if (tool in ("READ_SOURCE", "READ_SDK") and not isinstance(data.get("lines"), list)
                    and (evidence not in excerpts or "excerpt" not in excerpts[evidence][0]
                         or excerpts[evidence][0].get("excerptOmittedForContext"))):
                data = {key: value for key, value in data.items() if key not in {"lines", "range", "file"}}
            if tool in ("READ_SOURCE", "READ_SDK") and not isinstance(data.get("lines"), list):
                excerpt_value = excerpts.get(evidence_key(evidence))
                recalled_data = recalled_item.get("data", {}) if recalled_item else {}
                if (recalled_item and recalled_item.get("tool") in ("READ_SOURCE", "READ_SDK")
                        and isinstance(recalled_data.get("lines"), list)):
                    data = recalled_data
                    source_ranges = recalled_item.get("sourceRanges", source_ranges)
                if (not isinstance(data.get("lines"), list) and excerpt_value and "excerpt" in excerpt_value[0]
                        and not excerpt_value[0].get("excerptOmittedForContext")):
                    excerpt, ref = excerpt_value
                    span = {"file": excerpt.get("file"), "first": ref.get("first"),
                            "last": ref.get("last")}
                    displayed = visible_source_lines(excerpt)
                    line_numbers = [number for number in displayed if span["first"] <= number <= span["last"]]
                    lines = [displayed[number] for number in line_numbers]
                    source_ranges = [{"file": span["file"], "first": number, "last": number}
                                     for number in line_numbers]
                    data = {**data, "file": next((file for file in files if file.get("id") == span["file"]), {}),
                            "range": span, "lines": lines}
            if tool == "SNAPSHOT" and not data.get("selectorTokens"):
                snapshot = snapshots.get(evidence_key(evidence), {})
                recalled_data = recalled_item.get("data", {}) if recalled_item else {}
                selector_tokens = recalled_data.get("selectorTokens", []) or [
                    {key: entry[key] for key in ("token", "tag", "attribute", "provenance")}
                    for entry in tokens if evidence_key(entry.get("evidence")) ==
                    evidence_key(snapshot.get("evidence"))]
                data = {**data, "selectorTokens": selector_tokens,
                        "sanitizedHtml": "<" + "><".join(snapshot.get("tagSequence", [])) + ">"}
            if tool == "RECALL_EVIDENCE":
                target = receipt.get("data", {}).get("recalledEvidence")
                detail = recalled.get(evidence_key(target), {})
                data = {"recalledEvidence": target, "retrievedTool": detail.get("tool"),
                        "retrieved": detail.get("data", {})}
            restored.append({**turn, "receipt": {**receipt, "data": data, "sourceRanges": source_ranges}})
        return include_visible_collector_sources(context, restored)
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
            signal = next((value for value in runs if value.get("evidence") == evidence), runs[-1])
            data = {"events": signal.get("events", []), "failureFrames": signal.get("failureFrames", [])}
        elif tool == "COMPARE":
            comparison = next((value for value in overview.get("comparisons", [])
                               if value.get("evidence") == evidence), {})
            data = {key: comparison[key] for key in ("exactEqual", "normalized") if key in comparison}
        elif tool == "SEARCH_SOURCE":
            data = {"files": files, "hits": overview.get("sourceHits", [])}
        elif tool in ("READ_SOURCE", "READ_SDK"):
            excerpt_value = excerpts.get(evidence_key(evidence))
            recalled_value = recalled.get(evidence_key(evidence))
            if (recalled_value and recalled_value.get("tool") in ("READ_SOURCE", "READ_SDK")
                    and isinstance(recalled_value.get("data", {}).get("lines"), list)):
                data = recalled_value["data"]
                source_ranges = recalled_value.get("sourceRanges", source_ranges)
            if (not isinstance(data.get("lines"), list) and excerpt_value and "excerpt" in excerpt_value[0]
                    and not excerpt_value[0].get("excerptOmittedForContext")):
                excerpt, ref = excerpt_value
                span = {"file": excerpt.get("file"), "first": ref.get("first"), "last": ref.get("last")}
                displayed = visible_source_lines(excerpt)
                line_numbers = [number for number in displayed if span["first"] <= number <= span["last"]]
                if line_numbers:
                    lines = [displayed[number] for number in line_numbers]
                    source_ranges = [{"file": span["file"], "first": number, "last": number}
                                     for number in line_numbers]
                    data = {"file": next((file for file in files if file.get("id") == span["file"]), {}),
                            "range": span, "lines": lines}
        elif tool == "SNAPSHOT":
            snapshot = snapshots.get(evidence_key(evidence), {})
            recalled_data = recalled.get(evidence_key(evidence), {}).get("data", {})
            selector_tokens = recalled_data.get("selectorTokens", []) or [
                {key: entry[key] for key in ("token", "tag", "attribute", "provenance")}
                for entry in tokens if evidence_key(entry.get("evidence")) ==
                evidence_key(snapshot.get("evidence"))]
            data = {"selectorTokens": selector_tokens,
                    "sanitizedHtml": "<" + "><".join(snapshot.get("tagSequence", [])) + ">"}
        elif tool == "RECALL_EVIDENCE":
            target = evidence_key((item.get("arguments") or {}).get("evidence", ""))
            recalled = next((value for value in overview.get("recalledEvidence", [])
                             if value.get("evidence") == target), None)
            data = {"recalledEvidence": target, "retrieved": recalled.get("data", {}) if recalled else {}}
        receipt = {"id": evidence, "status": status, "data": data, "sourceRanges": source_ranges}
        restored.append({"step": item.get("step"),
                         "choice": {"tool": tool, "arguments": item.get("arguments", {})},
                         "receipt": receipt})
    return include_visible_collector_sources(context, restored)


def require_successful_tools(history):
    for turn in history:
        if turn["receipt"]["status"] != "OK":
            raise RuntimeError("A required tool in the offline demonstration did not succeed")


def _require_transaction_evidence(condition, message):
    if not condition:
        raise ValueError(message)


def transaction_findings(context):
    packet = context["evidenceOverview"]["collectedEvidence"]
    by_kind = {item["kind"]: item for item in packet if item["kind"] != "SOURCE"}
    runtime = by_kind["RUNTIME"]
    current, baseline = by_kind["SNAPSHOT"], by_kind["BASELINE"]
    proof = by_kind["PARSER_COMPATIBILITY"]
    _require_transaction_evidence(any(event["operation"] == "GET_TRANSACTIONS" and event["kind"] == "MATCH_COUNT" and event["count"] == 0
                for event in runtime["runtime"]["events"]), "Missing the zero-match runtime observation")
    _require_transaction_evidence(proof["currentCapture"] == current["contentSha256"]
            and proof["baselineCapture"] == baseline["contentSha256"], "Proof did not bind both captures")
    old_id, new_id = proof["oldId"], proof["newId"]
    for capture, selector in ((baseline, old_id), (current, new_id)):
        _require_transaction_evidence(any(token["tag"] == "table" and token["attribute"] == "id" and token["token"] == selector
                    for token in capture["selectorTokens"]), "Missing a reviewed table selector")
    source = next(item for item in packet if item["kind"] == "SOURCE"
                  and any("private static List<Transaction> readTransactions(" in line for line in item["lines"]))
    _require_transaction_evidence(source["lines"][-1].strip() == "}" and any("TRANSACTIONS_TABLE_ELEMENT" in line for line in source["lines"]),
            "Missing the complete pinned transaction method")
    references = [{key: source[key] for key in ("evidence", "file", "first", "last")}]
    citations = [item["evidence"] for item in (runtime, current, baseline)]
    facts = [{"statement": "The pinned transaction table lookup reports no matches after the table identifier changes.",
              "evidence": citations}]
    hypotheses = [{"cause": f"The transaction table identifier changed from {old_id} to {new_id}.",
                   "impact": "Transaction extraction cannot read the reviewed table rows.",
                   "evidence": citations, "counterEvidence": [], "source": references}]
    plan = [{"change": "Support both verified table identifiers while retaining unique table lookup.",
             "test": "Compare exact transaction snapshots for both layouts.",
             "preserve": "Preserve login, accounts, navigation and transaction record validation.",
             "negativeTest": "Reject ambiguous tables, malformed rows and duplicate transaction identifiers.",
             "source": references}]
    return action("SUBMIT_FINDINGS", disposition="FINDINGS", facts=facts, hypotheses=hypotheses,
                  unresolved=[], plan=plan, requirements=[
                      {"id": "PARSER_COMPATIBILITY", "question": "Verify the parsed table shape and fixture equivalence."}])

def transaction_patch(context):
    task = context["codingTask"]
    proof = task["parserCompatibility"]
    _require_transaction_evidence(task["validationProfile"]["name"] == "TRANSACTIONS" and
            any(row[0] == "PARSER_COMPATIBILITY" for row in task["scopeResolution"]),
            "Transaction validation and parser readiness were missing from the request")
    marker = "page.locator(V1Selectors.TRANSACTIONS_TABLE_ELEMENT)"
    for span in context["sourceRanges"]:
        for index, line in enumerate(span["lines"], span["first"]):
            if marker not in line:
                continue
            replacement = marker[:-1] + f' + ", table#{proof["newId"]}")'
            result = {"decision": "PATCH", "summary": "Support both verified transaction table identifiers.",
                      "evidence": ["c1", "c2", "c3"], "edits": [
                          {"file": span["file"], "first": index, "last": index, "evidence": span["evidence"],
                           "lines": [" " * span["indent"] + line.replace(marker, replacement)]}]}
            return Reply("SUCCESS", json.dumps({"result": result}), input_tokens=0, output_tokens=0)
    raise AssertionError("The complete authorized transaction lookup was absent")


class InvestigationFixture:
    async def complete(self, model, system, data, schema, output_cap):
        try:
            return await self._complete(model, system, data, schema, output_cap)
        except Exception as error:
            frame = traceback.extract_tb(error.__traceback__)[-1]
            print(f"offline investigation fixture exception type={type(error).__name__} "
                  f"at={frame.name}:{frame.lineno}", flush=True)
            raise

    async def _complete(self, model, system, data, schema, output_cap):
        context = json.loads(data)
        history = restore_compacted_history(context)
        try:
            require_successful_tools(history)
        except RuntimeError:
            return unsupported()
        evidence = receipts(history)
        overview = context.get("evidenceOverview", {})
        packet = overview.get("collectedEvidence", [])
        if any(item.get("kind") == "PARSER_COMPATIBILITY" for item in packet):
            return transaction_findings(context)
        packet_has_runtime = any(item.get("kind") == "RUNTIME" and item.get("status") == "OK"
                                 for item in packet)
        if "INCIDENT" not in evidence and not packet:
            return action("INCIDENT")
        if "RUN_EVIDENCE" not in evidence and not packet_has_runtime:
            return action("RUN_EVIDENCE", offset=0)
        source_identities = overview.get("collectedEvidenceProvenance", {}).get("sourceFiles", {})
        packet_sources = []
        for item in packet:
            if item.get("kind") != "SOURCE" or item.get("status") != "OK":
                continue
            span = {key: item.get(key) for key in ("file", "first", "last") if key in item}
            identity = source_identities.get(item.get("file"), {})
            if not isinstance(span.get("file"), str) or not isinstance(item.get("lines"), list):
                continue
            packet_sources.append({"id": item.get("evidence"), "status": "OK",
                                   "data": {"lines": item["lines"], "file": identity,
                                            "range": span}, "sourceRanges": [span],
                                   "role": item.get("role")})
        already_recalled = {evidence_key(turn["choice"].get("arguments", {}).get("evidence", ""))
                            for turn in history if turn["choice"]["tool"] == "RECALL_EVIDENCE"}
        reads = {}
        read_history = []
        for turn in history:
            if turn["choice"]["tool"] not in ("READ_SOURCE", "READ_SDK"):
                continue
            receipt = turn["receipt"]
            spans = receipt.get("sourceRanges") or [receipt.get("data", {}).get("range", {})]
            span = next((item for item in spans if isinstance(item, dict) and isinstance(item.get("file"), str)), None)
            arguments = turn["choice"].get("arguments", {})
            if span:
                reads[span["file"]] = receipt
            if span or isinstance(arguments.get("file"), str):
                read_history.append((receipt, spans, arguments))
        files = source_files(overview)
        frames = [frame for run in overview.get("runSignals", [])
                  for frame in run.get("failureFrames", []) if isinstance(frame, dict)]
        frames.extend(frame for item in packet if item.get("kind") == "RUNTIME"
                      for frame in (item.get("runtime") or {}).get("frames", []) if isinstance(frame, dict))
        files.extend(item.get("data", {}).get("file", {}) for item in packet_sources
                     if isinstance(item.get("data", {}).get("file"), dict))
        for receipt in packet_sources:
            span = receipt["sourceRanges"][0]
            reads.setdefault(span["file"], receipt)
        query_identifiers = [token for token in re.findall(r"[A-Za-z_][A-Za-z0-9_]*", LOGIN_LOOKUP)
                             if token not in {"page", "locator"}]
        packet_hits = []
        exact_packet_hits = []
        # Source excerpts from the pinned collector packet are projected into
        # the same citation-bearing read view. Treat them as already inspected
        # when deciding whether a separate SEARCH_SOURCE request is needed.
        for receipt in reads.values():
            span = next(iter(receipt.get("sourceRanges", [])), receipt.get("data", {}).get("range", {}))
            lines = receipt.get("data", {}).get("lines", [])
            if not isinstance(span, dict) or not isinstance(span.get("file"), str):
                continue
            for index, line in enumerate(lines):
                if not isinstance(line, str):
                    continue
                match = {"file": span["file"], "first": span.get("first", 1) + index,
                         "last": span.get("first", 1) + index}
                if LOGIN_LOOKUP in line:
                    exact_packet_hits.append(match)
                elif any(token in line for token in query_identifiers):
                    packet_hits.append(match)
        frame = next((frame for frame in frames if frame.get("site") == "SCRIPT_ENTRY"
                      and type(frame.get("line")) is int), None)
        if frame:
            entry = next((receipt["sourceRanges"][0]["file"] for receipt in packet_sources
                          if receipt.get("role") == "ENTRY"), None)
            if entry and entry not in reads:
                return action("READ_SOURCE", file=entry, first=frame["line"], lineCount=1)
        for receipt in packet_sources:
            span = receipt["sourceRanges"][0]
            lines = receipt["data"].get("lines", [])
            if any(LOGIN_LOOKUP in line for line in lines if isinstance(line, str)):
                exact_packet_hits.append({"file": span["file"], "first": span["first"], "last": span["last"]})
            elif any(any(token in line for token in query_identifiers)
                     for line in lines if isinstance(line, str)):
                packet_hits.append({"file": span["file"], "first": span["first"], "last": span["last"]})
        if "SEARCH_SOURCE" not in evidence and not packet_hits and not exact_packet_hits:
            return action("SEARCH_SOURCE", text=LOGIN_LOOKUP, offset=0)
        hits = exact_packet_hits or packet_hits or evidence.get("SEARCH_SOURCE", {}).get("data", {}).get("hits", [])
        if not hits:
            hits = context.get("evidenceOverview", {}).get("sourceHits", [])
        matching_reads = [span for read in reads.values()
                          for span in read.get("sourceRanges", [])
                          if any(LOGIN_LOOKUP in line or any(token in line for token in query_identifiers)
                                 for line in read["data"].get("lines", []))]
        if hits:
            hit = hits[0]
        elif matching_reads:
            hit = matching_reads[0]
        else:
            prior = next((receipt for receipt, _, _ in reversed(read_history)
                          if not isinstance(receipt.get("data", {}).get("lines"), list)
                          and evidence_key(receipt.get("id")) not in already_recalled), None)
            if prior:
                return recall_action(prior["id"], "search_miss")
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
        source = next((receipt for receipt in packet_sources
                       if receipt["sourceRanges"][0].get("file") == hit["file"]
                       and receipt["sourceRanges"][0].get("first", 0) <= hit.get("first", 0)
                       and receipt["sourceRanges"][0].get("last", -1) >= hit.get("last", hit.get("first", 0))), None)
        source = source or reads.get(hit["file"])
        source_ranges = (source.get("sourceRanges") or [source.get("data", {}).get("range", {})]) if source else []
        covers_hit = (source and isinstance(source.get("data", {}).get("lines"), list)
                      and any(span.get("file") == hit["file"]
                              and span.get("first", 0) <= hit["first"]
                              and span.get("last", 0) >= hit["last"]
                              for span in source_ranges))
        if not covers_hit:
            def covers(span):
                first = span.get("first")
                last = span.get("last")
                if type(last) is not int and type(first) is int and type(span.get("lineCount")) is int:
                    last = first + span["lineCount"] - 1
                return (span.get("file") == hit["file"] and type(first) is int and type(last) is int
                        and first <= hit["first"] and last >= hit["last"])
            prior = next((receipt for receipt, spans, arguments in reversed(read_history)
                          if any(covers(span) for span in spans) or covers(arguments)), None)
            if prior:
                if evidence_key(prior["id"]) not in already_recalled:
                    return recall_action(prior["id"], "source_range")
                return unsupported("PINNED_SOURCE_RANGE_STILL_UNAVAILABLE")
            return action("READ_SOURCE", file=hit["file"], first=hit["first"],
                          lineCount=min(20, hit["last"] - hit["first"] + 1))
        if "SNAPSHOT" not in evidence:
            packet_snapshot = next((item for item in packet if item.get("kind") == "SNAPSHOT"
                                    and item.get("status") == "OK"), None)
            if packet_snapshot:
                snapshot = {"id": packet_snapshot["evidence"], "status": "OK",
                            "data": {key: packet_snapshot[key] for key in
                                     ("sanitizedHtml", "selectorTokens", "contentSha256", "observation")
                                     if key in packet_snapshot}}
            else:
                return action("SNAPSHOT", id="anchor", offset=0)
        else:
            snapshot = evidence["SNAPSHOT"]
        verified_literals = [entry.get("token", "") for entry in snapshot["data"].get("selectorTokens", [])
                             if (entry.get("tag"), entry.get("attribute"), entry.get("provenance")) ==
                             ("form", "id", "TRUSTED_LITERAL")]
        verified_literals.extend(entry["token"] for entry in context.get("evidenceOverview", {}).get(
            "trustedSelectorTokens", []) if entry.get("evidence") == snapshot["id"]
            and (entry.get("tag"), entry.get("attribute"), entry.get("provenance")) ==
            ("form", "id", "TRUSTED_LITERAL") and isinstance(entry.get("token"), str))
        source_lines = source["data"].get("lines", [])
        if not verified_literals:
            if evidence_key(snapshot["id"]) not in already_recalled:
                return recall_action(snapshot["id"], "selector_provenance")
            return unsupported("TRUSTED_SELECTOR_LITERAL_UNAVAILABLE")
        if not isinstance(source_lines, list) or not any(LOGIN_LOOKUP in line for line in source_lines):
            if evidence_key(source["id"]) not in already_recalled:
                return recall_action(source["id"], "source_lines")
            return unsupported("PINNED_SELECTOR_SOURCE_UNAVAILABLE")
        ref = {"evidence": source["id"], **source_ranges[0]}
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


class CompactRepairFixture:
    """Offline control for the application-only selector repair."""

    @staticmethod
    def _reply(value):
        return Reply("SUCCESS", json.dumps({"result": value}), input_tokens=0, output_tokens=0)

    async def complete(self, model, system, data, schema, output_cap):
        if model != "gpt-6.2-sol" or output_cap != 1600:
            return unsupported("CODING_PROVIDER_CONTRACT_MISMATCH")
        try:
            context = json.loads(data)
            task = context["codingTask"]
            if task.get("validationProfile", {}).get("name") == "TRANSACTIONS":
                return transaction_patch(context)
            current, = task["forms"]["currentForms"]
            baseline, = task["forms"]["baselineForms"]
            replacement, legacy = current["trustedId"], baseline["trustedId"]
            runtime = next(item["evidence"] for item in context["evidence"] if item["kind"] == "RUNTIME")
            span = next(item for item in context["sourceRanges"]
                        if any("page.locator(V1Selectors.LOGIN_FORM)" in line for line in item["lines"]))
            index = next(index for index, line in enumerate(span["lines"])
                         if "page.locator(V1Selectors.LOGIN_FORM)" in line)
            selector = f"form#{legacy}, form#{replacement}"
            edits = [{"file": span["file"], "first": span["first"] + index, "last": span["first"] + index,
                      "evidence": span["evidence"], "lines": [" " * span.get("indent", 0) + span["lines"][index].replace(
                          "page.locator(V1Selectors.LOGIN_FORM)", f'page.locator("{selector}")')]}]
            controls = next(item for item in context["sourceRanges"] if item["file"] == span["file"]
                            and any("Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON)" in line
                                    for line in item["lines"]))
            index = next(index for index, line in enumerate(controls["lines"])
                         if "Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON)" in line)
            first = controls["first"] + index
            old = [" " * controls.get("indent", 0) + line for line in controls["lines"][index:index + 4]]
            if len(old) != 4 or "V1Selectors.PASSWORD" not in old[-1]:
                raise ValueError("Incomplete fixture control block")
            # The proof fixture is authored independently of the tests it runs.
            replacements = {"LOGIN_BUTTON": "submitSelector", "USERNAME": "usernameSelector", "PASSWORD": "passwordSelector"}
            new = [
                f'            boolean replacement = "{replacement}".equals(form.getAttribute("id"));',
                '            String submitSelector = replacement ? "button[type=submit]" : V1Selectors.LOGIN_BUTTON;',
                '            String usernameSelector = replacement ? "input[type=text]" : V1Selectors.USERNAME;',
                '            String passwordSelector = replacement ? "input[type=password]" : V1Selectors.PASSWORD;',
            ]
            for line in old:
                for constant, variable in replacements.items():
                    line = line.replace(f"form.locator(V1Selectors.{constant})", f"form.locator({variable})")
                new.append(line)
            edits.append({"file": controls["file"], "first": first, "last": first + 3,
                          "evidence": controls["evidence"], "lines": new})
            return self._reply({"decision": "PATCH", "summary": "Support the verified form and scoped login controls.",
                                "evidence": list(dict.fromkeys([runtime, span["evidence"], controls["evidence"]])),
                                "edits": edits})
        except (KeyError, StopIteration, TypeError, ValueError, IndexError):
            return self._reply({"decision": "ABSTAIN", "evidence": [],
                                "question": "The complete login form and control selection source is missing."})
