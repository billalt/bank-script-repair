# Architecture

Bank Script Repair is a local monorepo. The simulator provides a reproducible Java 21 runtime for synthetic bank-script failures. The eventual Python 3.12 repair workflow works from simulator diagnostics and captured snapshots using LangGraph.

## Module responsibilities

- `ngwi-simulator` runs synthetic scripts against the mock bank and reports the run outcome. It owns runtime behavior and uses the diagnostic contracts from `hintsdk`.
- `hintsdk` owns the shared Java contracts for hints and diagnostics.
- `bank-scripts` owns synthetic script fixtures and known failure cases.
- `mock-bank` is a Python 3.12 uv project for the local bank endpoints and synthetic responses used by the simulator and integration tests.
- `ai-platform` owns future LangGraph workflows for analyzing run evidence and proposing script repairs. It consumes evidence through data contracts.
- `snapshot-service` owns the capture, storage, and retrieval of synthetic run snapshots.
- `dashboard` presents run outcomes, evidence, and proposed repairs through local service interfaces.
- `infrastructure` owns local startup and service configuration.
- `integration-tests` verifies behavior across module boundaries using synthetic fixtures.
- `docs` records architecture and development conventions.

## Intended run flow

1. The simulator loads a fixture from `bank-scripts` and executes it against `mock-bank`.
2. It emits diagnostics using `hintsdk` contracts. The snapshot service records the run evidence needed to reproduce the failure.
3. The AI platform consumes run evidence and proposes a change to a synthetic script. The simulator reruns the fixture against the mock bank to assess the proposal.
4. The dashboard displays the original run, proposed repair, and verification outcome.

The root Maven reactor builds `hintsdk` and `ngwi-simulator`. The Maven Wrapper pins Maven, the parent POM pins the build plugins, and Maven Enforcer requires Java 21. The mock bank and AI platform are independent Python 3.12 projects managed with uv. The simulator will reach the mock bank through its local service interface.

The snapshot service, dashboard, and infrastructure can choose their build and runtime tooling when they gain an implementation. Store snapshots and other generated local data under `.local/` when those components are added.
