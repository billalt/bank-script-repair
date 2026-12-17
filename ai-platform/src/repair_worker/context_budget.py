"""Priority-first allocation for bounded, structured model contexts."""

from __future__ import annotations

from copy import deepcopy
from dataclasses import dataclass
from typing import Any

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

    for path in {item.section for item in items}:
        parent, key = section(path)
        parent.setdefault(key, [])
        if not isinstance(parent[key], list):
            raise ValueError("Context section must be a list")

    def measured():
        return input_cap(system, payload(envelope), schema)

    size = measured()
    if size > target:
        return None, ContextReport(size, target, tuple(item.label for item in items),
                                   {key: len(payload(value).encode("ascii")) for key, value in envelope.items()})

    omitted = []
    for item in items:
        chosen = None
        parent, key = section(item.section)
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
            omitted.append(item.label)
            continue
        parent[key].append(deepcopy(chosen[0]))
        size = chosen[1]

    section_sizes = {key: len(payload(value).encode("ascii")) for key, value in envelope.items()}
    return payload(envelope), ContextReport(size, target, tuple(omitted), section_sizes)


def historical_items(matches: list | None, section: tuple[str, ...]) -> list[ContextItem]:
    """Create optional, bounded historical context after current evidence items."""
    result = []
    for match in (matches or [])[:5]:
        if not isinstance(match, dict) or not isinstance(match.get("id"), str):
            continue
        repair = match.get("repair") if isinstance(match.get("repair"), str) else ""
        identifier = {"id": match["id"]}
        if isinstance(match.get("similarity"), (int, float)):
            identifier["similarity"] = match["similarity"]
        variants = [identifier]
        for limit in (72, 160):
            compact = {**identifier, "repair": repair[:limit]}
            if compact not in variants:
                variants.append(compact)
        # Full advisory metadata is useful when it is both bounded and fits.
        if len(payload(match).encode("ascii")) <= 500 and match not in variants:
            variants.append(deepcopy(match))
        result.append(ContextItem(section, tuple(variants), f"historical:{match['id']}"))
    return result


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
