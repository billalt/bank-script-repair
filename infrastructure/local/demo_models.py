"""Offline provider for the selector-only Mock Bank demo, using genuine tool receipts."""

import json
import hashlib
import re
import traceback

from repair_worker.provider import Reply

LOGIN_LOOKUP = "page.locator(V1Selectors.LOGIN_FORM)"
AFFECTED_TEST_LOOKUP = "v2ReportsMissingV1LoginForm"
RELATED_LAYOUT_TEST_LOOKUP = "standaloneProcessKeepsOutputSafeWithInheritedDebugSettings"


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


class RepairFixture:
    async def complete(self, model, system, data, schema, output_cap):
        context = json.loads(data)
        history = restore_compacted_history(context, "untrustedEvidence")
        try:
            require_successful_tools(history)
        except RuntimeError:
            return unsupported()
        snapshots = [turn["receipt"] for turn in history if turn["choice"]["tool"] == "SNAPSHOT"
                     and turn["receipt"]["id"].startswith(("r-", "c")) and turn["receipt"]["status"] == "OK"]
        for item in context.get("evidenceOverview", {}).get("collectedEvidence", []):
            if item.get("kind") == "SNAPSHOT" and item.get("status") == "OK" and isinstance(item.get("evidence"), str):
                snapshots.append({"id": item["evidence"], "status": "OK", "data": {
                    "selectorTokens": item.get("selectorTokens", []),
                    "sanitizedHtml": item.get("sanitizedHtml", ""),
                    "observation": item.get("observation")}})
        if not snapshots:
            return action("SNAPSHOT", id="anchor", offset=0)
        snapshot = snapshots[-1]
        current_snapshot_turn = next((turn for turn in reversed(history)
                                      if turn["choice"].get("tool") == "SNAPSHOT"
                                      and turn["receipt"].get("id") == snapshot.get("id")), None)
        current_snapshot_ref = ((current_snapshot_turn or {}).get("choice", {}).get("arguments", {})
                                .get("id"))
        already_recalled = {evidence_key(turn["choice"].get("arguments", {}).get("evidence", ""))
                            for turn in history if turn["choice"]["tool"] == "RECALL_EVIDENCE"}
        form_evidence = {}
        verified_dom_ids = set()
        verified_control_ids = set()
        def add_forms(entries, evidence):
            for entry in entries:
                if (isinstance(entry.get("token"), str) and entry.get("attribute") == "id"
                        and entry.get("provenance") == "TRUSTED_LITERAL"):
                    verified_dom_ids.add(entry["token"])
                    if entry.get("tag") in {"input", "button"}:
                        verified_control_ids.add(entry["token"])
                if (isinstance(entry.get("token"), str)
                        and (entry.get("tag"), entry.get("attribute"), entry.get("provenance")) ==
                        ("form", "id", "TRUSTED_LITERAL")):
                    form_evidence.setdefault(entry["token"], set()).add(evidence)

        add_forms(snapshot["data"].get("selectorTokens", []), evidence_key(snapshot["id"]))
        anchor_ids = {evidence_key(snapshot["id"])}
        # Parent and child agents can independently read the same authorized
        # observation. Bind provenance by the immutable observation reference
        # from the recorded SNAPSHOT action, never by a descriptive label.
        if current_snapshot_ref is not None:
            for turn in history:
                choice = turn.get("choice", {})
                if (choice.get("tool") == "SNAPSHOT"
                        and (choice.get("arguments") or {}).get("id") == current_snapshot_ref
                        and turn.get("receipt", {}).get("status") == "OK"):
                    anchor_ids.add(evidence_key(turn["receipt"].get("id")))
            for item in context.get("evidenceOverview", {}).get("snapshots", []):
                item_ids = [item.get("evidence"), *item.get("alsoReturnedBy", [])]
                if any(evidence_key(identifier) in anchor_ids for identifier in item_ids):
                    anchor_ids.update(evidence_key(identifier) for identifier in item_ids)
        cited_ids = set()
        def collect_citations(value):
            if isinstance(value, dict):
                for key, child in value.items():
                    if key in {"evidence", "counterEvidence"}:
                        values = child if isinstance(child, list) else [child]
                        cited_ids.update(evidence_key(item) for item in values if isinstance(item, str))
                    collect_citations(child)
            elif isinstance(value, list):
                for child in value:
                    collect_citations(child)
        collect_citations(context.get("acceptedInvestigation", {}))
        for turn in history:
            receipt_id = evidence_key(turn.get("receipt", {}).get("id"))
            if (turn.get("choice", {}).get("tool") == "SNAPSHOT"
                    and receipt_id in anchor_ids | cited_ids):
                add_forms(turn.get("receipt", {}).get("data", {}).get("selectorTokens", []), receipt_id)
        for entry in context.get("evidenceOverview", {}).get("trustedSelectorTokens", []):
            evidence = evidence_key(entry.get("evidence"))
            if evidence in anchor_ids | cited_ids:
                add_forms([entry], evidence)
        forms = list(form_evidence)
        if not forms and evidence_key(snapshot["id"]) not in already_recalled:
            return recall_action(snapshot["id"], "coding_selector_provenance")
        if not forms:
            prior_anchor = next((turn["receipt"].get("id") for turn in reversed(history)
                                 if turn.get("choice", {}).get("tool") == "SNAPSHOT"
                                 and evidence_key(turn.get("receipt", {}).get("id")) in anchor_ids
                                 and evidence_key(turn.get("receipt", {}).get("id")) not in already_recalled), None)
            if prior_anchor:
                return recall_action(prior_anchor, "parent_anchor_selector_provenance")
            recalled_token_count = sum(len(item.get("data", {}).get("selectorTokens", []))
                                       for item in context.get("evidenceOverview", {}).get("recalledEvidence", [])
                                       if item.get("tool") == "SNAPSHOT")
            print("offline selector provenance unavailable "
                  f"snapshotReceipts={len(snapshots)} anchorReceipts={len(anchor_ids)} "
                  f"overviewTokens={len(context.get('evidenceOverview', {}).get('trustedSelectorTokens', []))} "
                  f"recalledSnapshotTokens={recalled_token_count}", flush=True)
            return unsupported("TRUSTED_SELECTOR_LITERAL_UNAVAILABLE")
        if len(forms) != 1:
            return unsupported("TRUSTED_SELECTOR_LITERAL_AMBIGUOUS")
        replacement, = forms
        selector_evidence = sorted(form_evidence[replacement])[0]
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
        if not login_file:
            login_file = next((receipt.get("data", {}).get("file") for receipt in reversed(source_reads)
                               if receipt.get("data", {}).get("file", {}).get("path", "")
                               .endswith("/MockBankV1Login.java")), None)
        if not login_file:
            login_receipt = next((receipt for receipt in reversed(source_reads)
                                  if isinstance(receipt.get("data", {}).get("lines"), list)
                                  and any(LOGIN_LOOKUP in line for line in receipt["data"]["lines"])), None)
            if login_receipt:
                span = (login_receipt.get("sourceRanges") or [{}])[0]
                login_file = {"id": span.get("file")}
        if not login_file:
            selector_search = next((turn for turn in reversed(history)
                                    if turn["choice"].get("tool") == "SEARCH_SOURCE"
                                    and turn["choice"].get("arguments", {}).get("text") == LOGIN_LOOKUP
                                    and turn["receipt"].get("status") == "OK"), None)
            if not selector_search:
                return action("SEARCH_SOURCE", text=LOGIN_LOOKUP, offset=0)
            selector_hit = next((hit for hit in selector_search["receipt"].get("data", {}).get("hits", [])
                                 if isinstance(hit.get("file"), str)), None)
            if not selector_hit:
                return unsupported("PINNED_LOGIN_SELECTOR_NOT_FOUND")
            login_file = next((file for file in files if file.get("id") == selector_hit["file"]),
                              {"id": selector_hit["file"]})
        source_edit_present = bool(login_file and login_file["id"] in staged_files)
        if not source_edit_present:
            source = next((receipt for receipt in reversed(source_reads)
                           if isinstance(receipt.get("data", {}).get("lines"), list)
                           and receipt["data"]["lines"]
                           and all(marker in "\n".join(receipt["data"]["lines"])
                                   for marker in required_source)), None)
            if source is None:
                # The deterministic collector may already have located the
                # failing call site but returned only a narrow citation span.
                # Read adjacent pinned source directly instead of repeating a
                # repository search for evidence the packet already names.
                packet_callsite = next((receipt for receipt in source_reads
                                        if receipt.get("id", "").startswith("c")
                                        and any(LOGIN_LOOKUP in line for line in
                                                receipt.get("data", {}).get("lines", []))), None)
                if packet_callsite:
                    span = packet_callsite.get("data", {}).get("range") or packet_callsite["sourceRanges"][0]
                    packet_lines = packet_callsite.get("data", {}).get("lines", [])
                    # When the collector already provides the exact call site
                    # and the only trusted DOM change is the form identifier,
                    # the receipt is sufficient to stage this one-line edit.
                    # Requiring a wider read here duplicates evidence and can
                    # crowd the coding context; aliases remain unusable.
                    if not verified_control_ids and len(forms) == 1:
                        revised = [line.replace(
                            LOGIN_LOOKUP,
                            f'page.locator(V1Selectors.LOGIN_FORM + ", #{replacement}")')
                                   for line in packet_lines]
                        if (LOGIN_LOOKUP in "\n".join(packet_lines)
                                and any(a != b for a, b in zip(packet_lines, revised, strict=True))):
                            return action("EDIT_SOURCE", **span, evidence=packet_callsite["id"], lines=revised)
                    omitted_read = next((turn for turn in reversed(history)
                                         if turn.get("choice", {}).get("tool") == "READ_SOURCE"
                                         and turn.get("receipt", {}).get("status") == "OK"
                                         and not all(marker in "\n".join(turn.get("receipt", {}).get("data", {})
                                                                               .get("lines", []))
                                                     for marker in required_source)
                                         and turn.get("receipt", {}).get("id", "").startswith("r-")
                                         and any(ref.get("file") == span["file"] for ref in
                                                 turn.get("receipt", {}).get("sourceRanges", []))
                                         and evidence_key(turn.get("receipt", {}).get("id")) not in already_recalled),
                                        None)
                    if omitted_read:
                        return recall_action(omitted_read["receipt"]["id"], "omitted_source_receipt")
                    return action("READ_SOURCE", file=span["file"], first=max(1, span["first"] - 6),
                                  lineCount=20)
                selector_search = next((turn for turn in reversed(history)
                                        if turn["choice"].get("tool") == "SEARCH_SOURCE"
                                        and turn["choice"].get("arguments", {}).get("text") == LOGIN_LOOKUP
                                        and turn["receipt"].get("status") == "OK"), None)
                if not selector_search:
                    return action("SEARCH_SOURCE", text=LOGIN_LOOKUP, offset=0)
                selector_hits = selector_search["receipt"].get("data", {}).get("hits", [])
                selector_hit = next((hit for hit in selector_hits if hit.get("file") == login_file["id"]), None)
                if not selector_hit:
                    return unsupported("PINNED_LOGIN_SELECTOR_NOT_FOUND")
                first = max(1, selector_hit["first"] - 6)
                return action("READ_SOURCE", file=login_file["id"], first=first, lineCount=20)
            original = source["data"].get("lines", [])
            block = "\n".join(original)
            if LOGIN_LOOKUP not in block:
                return unsupported("PINNED_LOGIN_SELECTOR_NOT_PRESENT")
            if not all(marker in block for marker in required_source):
                return unsupported("PINNED_LOGIN_CONTROLS_NOT_INSPECTED")
            if not literal_present:
                return unsupported("TRUSTED_LOGIN_LITERAL_MISSING")
            source_range = source["data"].get("range") or source["sourceRanges"][0]
            replacements = {
                "page.locator(V1Selectors.LOGIN_FORM)":
                    f'page.locator(V1Selectors.LOGIN_FORM + ", #{replacement}")',
            }
            # Extend only controls whose literals are verified in the current
            # snapshot. The selector-only fixture changes the form ID alone;
            # the richer synthetic layout may independently change controls.
            for token, selector, fallback in (
                ("submit-login", "form.locator(V1Selectors.LOGIN_BUTTON)",
                 'form.locator(V1Selectors.LOGIN_BUTTON + ", #submit-login")'),
                ("sign-in-username", "form.locator(V1Selectors.USERNAME)",
                 'form.locator(V1Selectors.USERNAME + ", #sign-in-username")'),
                ("sign-in-password", "form.locator(V1Selectors.PASSWORD)",
                 'form.locator(V1Selectors.PASSWORD + ", #sign-in-password")'),
            ):
                if token in verified_dom_ids:
                    replacements[selector] = fallback
            revised, changed = [], set()
            for line in source["data"]["lines"]:
                updated = line
                for original, alternate in replacements.items():
                    if original in updated:
                        updated = updated.replace(original, alternate)
                        changed.add(original)
                revised.append(updated)
            if LOGIN_LOOKUP not in "\n".join(source["data"]["lines"]) or changed != set(replacements):
                return unsupported("PINNED_LOGIN_CONTROLS_NOT_INSPECTED")
            return action("EDIT_SOURCE", **source_range, evidence=source["id"], lines=revised)
        source_file_id = source_file.get("id") if source_file else None
        test_reads = [receipt for receipt in source_reads if any(
            span.get("file") == source_file_id for span in receipt.get("sourceRanges", []))]
        def affected_test_search(turn):
            if (turn.get("choice", {}).get("tool") != "SEARCH_SOURCE"
                    or turn.get("receipt", {}).get("status") != "OK"):
                return False
            hits = turn.get("receipt", {}).get("data", {}).get("hits", [])
            if not isinstance(hits, list):
                return False
            return any(hit.get("file") == source_file_id if source_file_id else
                       hit.get("file") != login_file["id"] for hit in hits if isinstance(hit, dict))

        # Query text is deliberately compacted from old history. Identify the
        # affected-test search by its distinct pinned file result, preserving
        # the first such receipt so a later empty duplicate cannot shadow a
        # recalled successful search.
        test_search = next((turn for turn in history if affected_test_search(turn)), None)
        if not test_search and not test_reads:
            # The bounded prompt may omit the catalog. Search remains an
            # authorized discovery path; the subsequent read supplies the
            # pinned path and digest before any test edit is staged.
            return action("SEARCH_SOURCE", text=AFFECTED_TEST_LOOKUP, offset=0)
        hits = (test_search or {}).get("receipt", {}).get("data", {}).get("hits", [])
        overview_hits = context.get("evidenceOverview", {}).get("sourceHits", [])
        if not hits and (not source_file_id or any(hit.get("file") == source_file_id for hit in overview_hits)):
            # When the catalog was compacted, a cited overview hit remains a
            # valid discovery result. Do not substitute a different file's hit
            # for a known affected test file.
            hits = overview_hits
        if (not test_reads and source_file_id and hits
                and not any(hit.get("file") == source_file_id for hit in hits)):
            if ((test_search or {}).get("choice", {}).get("arguments", {}).get("text")
                    != AFFECTED_TEST_LOOKUP):
                return action("SEARCH_SOURCE", text=AFFECTED_TEST_LOOKUP, offset=0)
            search_id = (test_search or {}).get("receipt", {}).get("id", "")
            if test_search and evidence_key(search_id) not in already_recalled:
                return recall_action(search_id, "affected_test_search")
            return unsupported("TEST_EXPECTATION_SEARCH_MISSING")
        if not hits and test_search:
            search_id = test_search["receipt"].get("id", "")
            if evidence_key(search_id) not in already_recalled:
                return recall_action(search_id, "affected_test_search")
            recalled_search = next((turn for turn in history if turn["choice"].get("tool") == "RECALL_EVIDENCE"
                                    and evidence_key(turn["choice"].get("arguments", {}).get("evidence", ""))
                                    == evidence_key(search_id)), None)
            hits = ((recalled_search or {}).get("receipt", {}).get("data", {})
                    .get("retrieved", {}).get("hits", []))
        test_file_id = source_file_id or next(
            (span.get("file") for receipt in test_reads for span in receipt.get("sourceRanges", [])), None) or next(
            (hit.get("file") for hit in hits if isinstance(hit.get("file"), str)), None)
        if not test_file_id:
            search_id = (test_search or {}).get("receipt", {}).get("id", "")
            if test_search and evidence_key(search_id) not in already_recalled:
                return recall_action(search_id, "affected_test_search")
            return unsupported("TEST_EXPECTATION_SEARCH_MISSING")
        if not test_reads:
            test_reads = [receipt for receipt in source_reads if any(
                span.get("file") == test_file_id for span in receipt.get("sourceRanges", []))]
        test_edit_present = test_file_id in staged_files
        if not test_edit_present:
            if not test_reads:
                hit = next((item for item in hits if item.get("file") == test_file_id), None)
                if not hit:
                    search_id = (test_search or {}).get("receipt", {}).get("id", "")
                    if test_search and evidence_key(search_id) not in already_recalled:
                        return recall_action(search_id, "affected_test_search")
                    return unsupported("TEST_EXPECTATION_SEARCH_MISSING")
                return action("READ_SOURCE", file=test_file_id, first=max(1, hit["first"] - 1), lineCount=10)
            test_read = test_reads[-1]
            lines = test_read.get("data", {}).get("lines", [])
            contract = "\n".join(lines) if isinstance(lines, list) else ""
            if not all(marker in contract for marker in
                       (AFFECTED_TEST_LOOKUP, 'setLayout("v2")', "assertFailure(",
                        "FailureReason.SELECTOR_MISMATCH", "#loginForm")):
                return unsupported("TEST_EXPECTATION_CONTRACT_MISMATCH")
            span = complete_source_span(test_read, lines)
            if span is None:
                test_evidence = test_read.get("id")
                if test_evidence and evidence_key(test_evidence) not in already_recalled:
                    return recall_action(test_evidence, "complete_affected_test_source")
                return unsupported("COMPLETE_TEST_SOURCE_RANGE_UNAVAILABLE")
            revised = [
                "    @Test",
                "    void v2SupportsVerifiedReplacementLoginForm() throws Exception {",
                '        setLayout("v2");',
                "",
                "        try (AuthenticatedSession session = login.login(config(DEMO_PASSWORD))) {",
                '            assertEquals(baseUri.resolve("/accounts"), URI.create(session.page().url()));',
                "        }",
                "    }",
            ]
            return action("EDIT_SOURCE", **span, evidence=test_read["id"], lines=revised)
        # A repaired layout changes the expected outcome in every test that
        # asserted the old V2 failure. Keep the independent debug-safety test,
        # but make its V2 branch assert the successful path like its V1 branch.
        # This fixture follows pinned source evidence and does not invent
        # selectors or edits from the incident classification.
        related_search = next((turn for turn in history if turn["choice"].get("tool") == "SEARCH_SOURCE"
                               and turn["choice"].get("arguments", {}).get("text") == RELATED_LAYOUT_TEST_LOOKUP
                               and turn["receipt"].get("status") == "OK"), None)
        related_read = next((receipt for receipt in source_reads if any(
            span.get("file") == test_file_id for span in receipt.get("sourceRanges", []))
                             and any(RELATED_LAYOUT_TEST_LOOKUP in line
                                     for line in receipt.get("data", {}).get("lines", []))), None)
        # The source excerpt is itself the durable evidence of a completed
        # search/read path. Older search arguments may be compacted from turn
        # history, so check the visible read before issuing a duplicate search.
        related_hits = [hit for hit in related_search["receipt"].get("data", {}).get("hits", [])
                        if hit.get("file") == test_file_id] if related_search else []
        if not related_read and not related_search:
            return action("SEARCH_SOURCE", text=RELATED_LAYOUT_TEST_LOOKUP, offset=0)
        if not related_read and related_hits:
            hit = related_hits[0]
            return action("READ_SOURCE", file=test_file_id, first=max(1, hit["first"] - 2), lineCount=20)
        if related_read:
            lines = related_read.get("data", {}).get("lines", [])
            target = next((index for index, line in enumerate(lines)
                           if 'if (layout.equals("v1"))' in line), None)
            if target is not None:
                replacement = lines[target].replace('if (layout.equals("v1"))',
                                                     'if (layout.equals("v1") || layout.equals("v2"))')
                span = related_read.get("data", {}).get("range") or related_read["sourceRanges"][0]
                line_no = span["first"] + target
                already_staged = any(edit.get("file") == test_file_id
                                     and type(edit.get("first")) is int
                                     and type(edit.get("last")) is int
                                     and edit["first"] <= line_no <= edit["last"]
                                     for edit in context.get("stagedEdits", []) if isinstance(edit, dict))
                already_staged = already_staged or any(
                    turn.get("choice", {}).get("tool") == "EDIT_SOURCE"
                    and turn.get("choice", {}).get("arguments", {}).get("file") == test_file_id
                    and type(turn.get("choice", {}).get("arguments", {}).get("first")) is int
                    and type(turn.get("choice", {}).get("arguments", {}).get("last")) is int
                    and turn["choice"]["arguments"]["first"] <= line_no <= turn["choice"]["arguments"]["last"]
                    for turn in history)
                if not already_staged:
                    return action("EDIT_SOURCE", file=test_file_id, first=line_no, last=line_no,
                                  evidence=related_read["id"], lines=[replacement])
        source_evidence = next((receipt for receipt in reversed(source_reads) if login_file and receipt.get("sourceRanges")
                                and receipt["sourceRanges"][0].get("file") == login_file["id"]), None)
        if not source_evidence:
            return unsupported("PINNED_LOGIN_SOURCE_RECEIPT_MISSING")
        return action("SUBMIT_PATCH", disposition="PATCH",
                      summary="Use the verified replacement login form and align its pinned integration expectation.",
                      evidence=list(dict.fromkeys([snapshot["id"], selector_evidence, source_evidence["id"],
                                                   *([test_reads[-1]["id"]] if test_reads else [])])))


class CompactRepairFixture:
    """Deterministic offline demo provider for the production C11.6 coding contract."""

    @staticmethod
    def _reply(value):
        return Reply("SUCCESS", json.dumps({"result": value}), input_tokens=0, output_tokens=0)

    async def complete(self, model, system, data, schema, output_cap):
        if model != "gpt-6.2-sol" or output_cap != 1600:
            return unsupported("CODING_PROVIDER_CONTRACT_MISMATCH")
        try:
            context = json.loads(data)
            overview = context["evidenceOverview"]
            packet = overview["collectedEvidence"]
            files = source_files(overview)
            file_by_id = {item.get("id"): item for item in files if isinstance(item, dict)}
            packet_items = packet if isinstance(packet, list) else packet.get("items", [])
            evidence_items = [item for item in packet_items
                              if isinstance(item, dict) and item.get("status") == "OK"]
            current_forms = context.get("codingTask", {}).get("verifiedFormMetadata", {}).get("currentForms", [])
            if current_forms:
                token = current_forms[0]["trustedId"]
            else:
                snapshot = next(item for item in evidence_items if item.get("kind") == "SNAPSHOT")
                token = next(item["token"] for item in snapshot.get("selectorTokens", [])
                             if item.get("provenance") == "TRUSTED_LITERAL" and item.get("tag") == "form"
                             and item.get("attribute") == "id")

            def prepared_span(path, marker, context_before=0, context_after=0):
                for excerpt in overview.get("sourceExcerpts", []):
                    file_id = excerpt["file"]
                    if not file_by_id.get(file_id, {}).get("path", "").endswith(path):
                        continue
                    visible = visible_source_lines(excerpt)
                    for number, line in visible.items():
                        if marker not in line:
                            continue
                        first, last = number - context_before, number + context_after
                        ref = next((r for r in excerpt.get("sourceRefs", [])
                                    if r["first"] <= first <= last <= r["last"]), None)
                        if ref and all(n in visible for n in range(first, last + 1)):
                            return {"file": file_id, "first": first, "last": last, "evidence": ref["evidence"],
                                    "lines": [visible[n] for n in range(first, last + 1)]}
                return None

            login = prepared_span("MockBankV1Login.java", "page.locator(V1Selectors.LOGIN_FORM)")
            if login is None:
                login = next(item for item in evidence_items if item.get("kind") == "SOURCE"
                             and item.get("role") == "FAILURE_REFERENCE"
                             and "MockBankV1Login.java" in file_by_id.get(item.get("file"), {}).get("path", "")
                             and any("V1Selectors.LOGIN_FORM" in line for line in item.get("lines", [])))
            login_line_index = next(index for index, line in enumerate(login["lines"])
                                    if "V1Selectors.LOGIN_FORM" in line)
            login_line = login["lines"][login_line_index]
            if not any(marker in login_line for marker in
                       ('getAttribute("method")', 'matchesTarget(', 'page.locator(V1Selectors.LOGIN_FORM)')):
                return unsupported("PINNED_LOGIN_CALLSITE_UNAVAILABLE")
            login_path = file_by_id.get(login.get("file"), {}).get("path", "")
            if not login_path.endswith("MockBankV1Login.java"):
                return unsupported("PINNED_LOGIN_SOURCE_UNAVAILABLE")
            test_file = next(item for item in files if item.get("path", "").endswith(
                "MockBankV1LoginIT.java"))
            # The collector includes the direct V2 expectation. A second
            # expectation in the same pinned test class governs the standalone
            # entry point and must be reviewed before changing the shared login.
            supplemental = next((turn for turn in context.get("untrustedEvidence", [])
                                 if turn.get("choice", {}).get("tool") == "READ_SOURCE"
                                 and turn.get("receipt", {}).get("status") == "OK"
                                 and any(span.get("file") == test_file["id"] and span.get("first", 0) <= 240
                                         <= span.get("last", 0)
                                         for span in turn.get("receipt", {}).get("sourceRanges", []))), None)
            visible_lines = {}
            supplemental_evidence = None
            for excerpt in overview.get("sourceExcerpts", []):
                if not isinstance(excerpt, dict) or excerpt.get("file") != test_file["id"]:
                    continue
                visible_lines.update(visible_source_lines(excerpt))
                reference = next((item for item in excerpt.get("sourceRefs", [])
                                  if item.get("first", 0) <= 240 <= item.get("last", 0)
                                  and isinstance(item.get("evidence"), str)), None)
                if reference is not None:
                    supplemental_evidence = reference["evidence"]
            if supplemental is None and 240 in visible_lines and supplemental_evidence:
                supplemental = {"visible": True}
            if supplemental is None:
                # Exercise the durable correction before supplying the bounded related-test request.
                malformed_range = context.get("remainingModelTurns") == 10
                return self._reply({
                    "decision": "NEEDS_MORE_EVIDENCE",
                    "question": "Inspect the related V2 integration expectations before changing shared login behavior.",
                    "requests": [{"tool": "READ_SOURCE", "arguments": {
                        "file": test_file["id"], "first": 240, "lineCount": 21 if malformed_range else 1}}],
                })
            direct_test = prepared_span("MockBankV1LoginIT.java", "void v2ReportsMissingV1LoginForm", 1, 7)
            if direct_test is None:
                direct_test = next(item for item in evidence_items if item.get("kind") == "SOURCE"
                               and item.get("role") == "RELATED_TEST"
                               and item.get("file") == test_file["id"]
                               and any("v2ReportsMissingV1LoginForm" in line for line in item.get("lines", [])))
            direct_span = {"file": direct_test["file"], "first": direct_test["first"],
                           "last": direct_test["last"], "evidence": direct_test["evidence"]}
            direct_lines = direct_test["lines"]
            direct_edit = {**direct_span,
                           "lines": [
                               "    @Test",
                               "    void v2SupportsVerifiedReplacementLoginForm() throws Exception {",
                               '        setLayout("v2");',
                               "",
                               "        try (AuthenticatedSession session = login.login(config(DEMO_PASSWORD))) {",
                               '            assertEquals(baseUri.resolve("/accounts"), URI.create(session.page().url()));',
                               "        }",
                               "    }",
                           ]}
            if not any("assertFailure(" in line and "#loginForm" in line for line in direct_lines):
                return unsupported("PINNED_V2_EXPECTATION_UNAVAILABLE")
            if supplemental.get("visible"):
                supplemental_line = visible_lines[240]
            else:
                receipt = supplemental["receipt"]
                span = next(span for span in receipt.get("sourceRanges", [])
                            if span.get("file") == test_file["id"] and span.get("first", 0) <= 240
                            <= span.get("last", 0))
                lines = receipt.get("data", {}).get("lines", [])
                zero_index = 240 - span["first"]
                supplemental_line = lines[zero_index] if 0 <= zero_index < len(lines) else ""
                supplemental_evidence = receipt["id"]
            if 'if (layout.equals("v1"))' not in supplemental_line:
                return unsupported("PINNED_RELATED_LAYOUT_EXPECTATION_UNAVAILABLE")
            evidence = list(dict.fromkeys([item.get("evidence") for item in evidence_items
                                           if item.get("kind") in {"RUNTIME", "SNAPSHOT"}
                                           and isinstance(item.get("evidence"), str)]))
            edits = [
                {"file": login["file"], "first": login["first"] + login_line_index,
                 "last": login["first"] + login_line_index, "evidence": login["evidence"],
                 "lines": [login_line.replace("page.locator(V1Selectors.LOGIN_FORM)",
                                               f'page.locator(V1Selectors.LOGIN_FORM + ", #{token}")')]},
                direct_edit,
                {"file": test_file["id"], "first": 240, "last": 240,
                 "evidence": supplemental_evidence,
                 "lines": [supplemental_line.replace('if (layout.equals("v1"))',
                                                      'if (layout.equals("v1") || layout.equals("v2"))')]},
            ]
            evidence.extend(edit["evidence"] for edit in edits)
            if any(not isinstance(identifier, str) for identifier in evidence):
                return unsupported("CODING_EVIDENCE_REFERENCE_MISSING")
            return self._reply({"decision": "PATCH",
                                "summary": "Use the verified form literal and update the affected V2 integration expectations.",
                                "evidence": list(dict.fromkeys(evidence)), "edits": edits})
        except (KeyError, StopIteration, TypeError, ValueError, IndexError):
            return unsupported("CODING_EVIDENCE_PACKET_INCOMPLETE")
