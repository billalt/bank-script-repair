"""Priority-first allocation for bounded, structured model contexts."""

from __future__ import annotations

from copy import deepcopy
import json
import math
from dataclasses import dataclass
from typing import Any

from .knowledge import HISTORICAL_GUIDANCE
from .provider import input_cap
from .worker import payload


@dataclass(frozen=True)
class ContextItem:
    """One evidence item, with compact-to-rich representations in priority order."""

    section: tuple[str, ...]
    variants: tuple[Any, ...]
    label: str


@dataclass(frozen=True)
class ContextReport:
    measured: int
    target: int
    omitted: tuple[str, ...]
    section_sizes: dict[str, int]


def allocate_context(system: str, schema, base: dict, items: list[ContextItem], target: int):
    """Start with a small envelope and admit prioritized items only when they fit.

    Each section in ``base`` must be an array. Variants are ordered from the
    smallest faithful representation to richer detail. The allocator never
    alters accepted values and never serializes full durable receipts unless an
    item explicitly requests them.
    """
    envelope = deepcopy(base)
    def section(path):
        parent = envelope
        for key in path[:-1]:
            parent = parent.setdefault(key, {})
        return parent, path[-1]

    for path in {item.section for item in items if not item.label.startswith("historical:")}:
        parent, key = section(path)
        parent.setdefault(key, [])
        if not isinstance(parent[key], list):
            raise ValueError("Context section must be a list")

    def measured():
        instructions = system + " " + HISTORICAL_GUIDANCE if envelope.get("untrustedHistoricalRepairs") else system
        return input_cap(instructions, payload(envelope), schema)

    size = measured()
    if size > target:
        return None, ContextReport(size, target, tuple(item.label for item in items),
                                   {key: len(payload(value).encode("ascii")) for key, value in envelope.items()})

    omitted = []
    for item in items:
        chosen = None
        parent, key = section(item.section)
        new_section = key not in parent
        parent.setdefault(key, [])
        for variant in item.variants:
            parent[key].append(deepcopy(variant))
            candidate_size = measured()
            if candidate_size <= target:
                chosen = (variant, candidate_size)
            parent[key].pop()
            # Variants are ordered by semantic richness, not serialized size:
            # a complete value may serialize smaller than a clipped value with
            # truncation metadata. Test every variant and keep the richest fit.
        if chosen is None:
            if new_section:
                del parent[key]
            omitted.append(item.label)
            continue
        parent[key].append(deepcopy(chosen[0]))
        size = chosen[1]

    section_sizes = {key: len(payload(value).encode("ascii")) for key, value in envelope.items()}
    return payload(envelope), ContextReport(size, target, tuple(omitted), section_sizes)


def history_text(value, limit):
    if not isinstance(value, str):
        return ""
    text = " ".join(value.split())
    if len(text) <= limit:
        return text
    return text[:limit - 3].rsplit(" ", 1)[0] + "..."


def historical_items(matches: list | None, section: tuple[str, ...]) -> list[ContextItem]:
    """Offer only useful summaries. A bare identifier is not a repair example."""
    result = []
    for match in (matches or [])[:5]:
        if not isinstance(match, dict) or not isinstance(match.get("id"), str):
            continue
        score = match.get("similarity")
        if type(score) not in (float, int) or not math.isfinite(score) or not 0 <= score <= 1:
            continue
        change = match.get("repair")
        if not isinstance(change, str) or not change.strip():
            continue
        causes = match.get("hypotheses")
        causes = causes if isinstance(causes, list) else []
        rationale = next((cause for cause in causes if isinstance(cause, str) and cause.strip()), "")
        identifier = {"id": match["id"], "similarity": round(score, 4)}
        validation = match.get("validation")
        variants = []
        for limit in (72, 160, 320):
            compact = {**identifier, "change": history_text(change, limit)}
            if rationale:
                compact["rationale"] = history_text(rationale, limit)
            if validation == "PASSED":
                compact["validation"] = validation
            if limit >= 160:
                compact.update({key: match[key] for key in ("run", "sourceRevision") if match.get(key)})
            if limit == 320 and match.get("changedFiles"):
                compact["changedFiles"] = match["changedFiles"]
            if compact not in variants:
                variants.append(compact)
        result.append(ContextItem(section, tuple(variants), f"historical:{match['id']}"))
    return result


def historical_allocation(system, schema, context, historical, report):
    envelope = json.loads(context)
    included = [match["id"] for match in envelope.pop("untrustedHistoricalRepairs", [])]
    eligible = {item.label.removeprefix("historical:") for item in
                historical_items(historical, ("untrustedHistoricalRepairs",))}
    decisions = {
        match["id"]: ("INCLUDED" if match["id"] in included else
                      "CONTEXT_LIMIT" if match["id"] in eligible else "INSUFFICIENT_SUMMARY")
        for match in (historical or [])[:5]
        if isinstance(match, dict) and isinstance(match.get("id"), str)
    }
    return {"inputUnits": input_cap(system, context, schema), "targetUnits": report.target,
            "currentOnlyUnits": input_cap(system, payload(envelope), schema),
            "decisions": decisions}


def action_arguments(tool: str, arguments: dict | None) -> dict:
    """Retain only fields needed to understand a persisted action in model context."""
    arguments = arguments if isinstance(arguments, dict) else {}
    fields = {
        "RUN_EVIDENCE": ("offset",), "OBSERVATIONS": ("offset",),
        "SNAPSHOT": ("id", "offset"), "COMPARE": (),
        "SEARCH_SOURCE": ("text", "offset"),
        "RESOLVE_SOURCE": ("symbol", "fromFile"),
        "READ_SOURCE": ("file", "first", "last", "lineCount"),
        "READ_SDK": ("file", "first", "last", "lineCount"),
        "RECALL_EVIDENCE": ("evidence",),
        "REQUEST_EVIDENCE": ("kind", "question"),
        "INCIDENT": (), "EDIT_SOURCE": ("file", "first", "last", "evidence"),
    }.get(tool, ())
    return {key: arguments[key] for key in fields if key in arguments}
