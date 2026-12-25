# AI agent workflows

The [Bank Connectivity Runtime](system-design.md#bank-execution-and-evidence-collection) and Bank Connectivity Worker provide the runtime evidence used by both agents.

[System design](system-design.md) · [Interview demo](interview-demo.md)

Both managed agents use the shared LangGraph builder in [`investigation.py`](../ai-platform/src/repair_worker/investigation.py). The Investigation Agent starts with `python -m repair_worker.investigation`. The Coding Agent starts with `python -m repair_worker.java_repair`, which invokes the same `run_worker` with `repair=True`. `run_worker` selects a deterministic provider in offline mode or the explicitly configured OpenAI adapter in live mode. `investigate_once` claims one job, validates the returned state, then invokes the graph. PostgreSQL owns the durable checkpoint. The Python graph is rebuilt from the claim, persisted turns and receipts after recovery.

## Investigation Agent

```mermaid
flowchart TD
    C["investigate_once: claim and validate"] --> R["restore"]
    R -->|Committed action without receipt| T["tool: advance recorded action"]
    R -->|Ready for a new turn| M["model: render context, reserve, dispatch and record"]
    M -->|Accepted action| T
    M -->|Bounded correction where allowed| M
    T -->|Continue evidence collection| M
    T -->|Findings or abstention| Z["End"]
    M -->|Readiness, budget or terminal failure| Z
```

| Function or node | Actual responsibility |
| --- | --- |
| `InvestigationQueue.admit` and `claim` | Require a classified, eligible diagnosis tied to the active registration. Open the pinned evidence and source. Persist the bounded evidence packet and block contradictory or incomplete mandatory evidence before reservation. |
| `InvestigationEvidence.collect` / `collectPinned` | Verify the terminal script trace and linked observation, reopen failure and baseline captures, and collect permitted source ranges and selector proof. Operation-specific gates check reviewed form or parser evidence. |
| `investigate_once`, `validate_claim`, `route_initial` | Restore `State` with `claim`, `turns`, `next`, `last_step` and `correction`. Resume a committed action without a receipt before requesting another model turn. |
| `available_decision`, `build_prompt`, `investigation_instructions` | Choose the strict schema for the current step and produce bounded user context from evidence IDs, receipt data, allowed source and optional history. System instructions define the task, allowed decisions and evidence standards. Prepared accounts and transaction requests use their final findings or abstention schema. |
| `model`, `parse_decision`, `InvestigationQueue.reserve` / `record` | Bind the rendered request to accounting, validate output and usage, and persist the accepted action or categorized failure. The general path can issue bounded corrections. Context, evidence, lease and budget failures terminate safely. |
| `tool`, `InvestigationEvidence.execute` | Advance the recorded action through a fenced API. The application runs the allowed read-only evidence operation and records a receipt. A final `SUBMIT_FINDINGS` action terminates the graph and can record findings or abstention. |

Wider investigation can inspect incident context, run evidence, observations, snapshots and comparisons, search or resolve pinned Java, read source or SDK excerpts, recall verified receipts, and request supervised evidence. These are typed application actions. The provider request itself carries a structured JSON schema with an empty native tool list. Findings distinguish supported facts, hypotheses, counter-evidence, unresolved questions, source citations, a repair plan and validation requirements. Incident Manager checks accepted references. A prepared one-turn investigation cannot dispatch a second model call. [Queue and evidence implementation](../incident-manager/src/main/java/local/bankscriptrepair/incident/)

## Verified coding package

```mermaid
flowchart LR
    F["Accepted investigation and citations"] --> Q["admitRepair and claim"]
    P["Pinned release source and verified captures"] --> T["CodingTaskPackage.prepare"]
    Q --> T
    V["Reviewed requirements and validation profile"] --> T
    T --> R{"Complete, consistent and editable?"}
    R -->|Yes| D["Persist READY package and digest"]
    R -->|No| B["Record missing evidence and block"]
```

`InvestigationQueue.admitRepair` requires completed findings and rechecks the diagnosis and pins. During the coding claim, `taskPackage` reuses a verified persisted package or calls `storePackage` and `CodingTaskPackage.prepare`. Preparation verifies source bytes and citations, parses Java declarations with `JavaSourceUnits`, and assembles complete authorized source ranges and dependencies. A citation can include adjacent declarations as read-only context. Only verified application edit ranges authorize a replacement. The resulting package binds current evidence, accepted findings, source and activation, preservation rules, the reviewed validation profile, and applicable parser proof and exact negative diagnostics. A package with essential gaps stays blocked before the model reservation. [Package preparation](../incident-manager/src/main/java/local/bankscriptrepair/incident/CodingTaskPackage.java)

## Coding Agent

```mermaid
flowchart TD
    C["investigate_once with repair enabled"] --> L["load_coding_package"]
    L -->|Ready and unused reservation| G["generate_patch"]
    L -->|Recorded terminal decision awaiting receipt| A["apply_recorded_decision"]
    L -->|Ineligible or exhausted| Z["End"]
    G -->|PATCH or ABSTAIN| A
    G -->|Context, budget, provider or output failure| Z
    A --> V["Validate replacements and build candidate or record abstention"]
    V --> Z
```

`load_coding_package` is the coding variant of `route_initial`. `generate_patch` reuses the shared `model` handler with `java_repair.build_prompt` and `CodingDecision`. The current version-3 path uses `application_prompt`, renders complete mandatory source and includes authorized replacement spans, current citations and reviewed constraints. The service binds the reservation to the package digest, the canonical Responses request digest and the measured input. The system prompt limits edits to the authorized Java application ranges and asks for a scoped patch or a concrete, evidence-backed abstention. The user payload supplies current case data, the exact edit surface, evidence, findings and applicable constraints.

`java_repair.parse_decision` translates one schema-valid `PATCH` or `ABSTAIN` into the durable final action. `apply_recorded_decision` uses the shared `tool` handler only to advance that action. `JavaRepairWorkspace.submission` checks scope and citations and constructs the diff from pinned originals. An abstention records the missing fact for the investigation side. A completed candidate goes to independent validation. Provider errors and invalid output do not earn a second call within the attempt. An authorized operator can retry an eligible terminal attempt as a new, separately accounted job.

**Why one tool-free call?** Deterministic preparation supplies evidence discovery, source resolution and edit authorization before generation. That leaves one bounded decision for the model. A single ticket caps spend and simplifies fenced recovery. Compilation, tests, behavioral checks and publication remain independent, so a model patch is a candidate rather than proof of a repair. [Coding prompt and parser](../ai-platform/src/repair_worker/java_repair.py) · [Provider request builder](../ai-platform/src/repair_worker/provider.py)

## Context allocation and accounting

`History.get` first checks for the durable retrieval selection. If it receives a query, it embeds the bounded query locally and submits the vector for scoped selection. `historical_items` builds optional context and `allocate_context` preserves mandatory evidence and source first. Historical matches may be excluded if they are incomplete or exceed the remaining capacity. `historical_allocation` records retrieval and actual prompt inclusion separately. The input target is 15,232 estimated units on the 16,000-unit bound with 768 units reserved as headroom. This estimator is not provider tokenization. The provider adapter supplies an output cap of 1,600 tokens.

The system and user inputs remain distinct in `responses_payload`. The structured output contract and empty native tool list are enforced by the adapter for both agents. The server reserves budget and validates leases independently of Python. RAG failure can leave the history section empty. Missing mandatory evidence or source remains a readiness failure. [Context allocator](../ai-platform/src/repair_worker/context_budget.py) · [Knowledge worker](../ai-platform/src/repair_worker/knowledge.py)
