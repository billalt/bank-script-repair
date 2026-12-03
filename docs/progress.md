# Project progress

## Roadmap

- **Component 1 · Project scaffold — complete.** Monorepo structure and local tooling established.
- **Component 2 · Mock Bank — complete.** Synthetic fixtures, signed sessions, two layouts, and runtime layout switching.
- **Component 3 · Java Bank Script — complete.** Shared API, Playwright login and extraction, standalone CLI, structured failures, and end-to-end tests.
- **Component 4 · NGWI Simulator — in progress.** The Spring Boot health endpoint, versioned script registry, strict execution models, isolated Java worker, and Docker process supervisor are complete through Step 4.7.
- **Later work.** Hint SDK diagnostics, snapshot capture and storage, the LangGraph repair workflow, and the dashboard.

## Approved checkpoint · Step 4.7

- The supervisor runs one non-root Linux ARM64 container and one fresh Java 21 worker JVM per admitted run. It reuses pinned artifact verification and loading, the authenticated Unix-domain socket, and the worker protocol through a framed relay. The container uses private PID and IPC namespaces and keeps Chromium's renderer sandbox enabled. The HTTP surface remains health-only.
- The supervisor persists launch intent before container creation and the full container ID before startup. It recovers late containers and abandoned runs by verified ownership and holds admission capacity until it confirms cleanup. A single monotonic deadline covers execution.
- Final review fixed the cleanup deadline so every attempt shares one bounded teardown budget. Recovery now discards unpublished journal files under the exclusive lease, and Docker removes anonymous volumes with the owned container.
- The final regression passed **358 Java unit tests, 69 Java integration tests, and 71 Mock Bank Python tests**, with no failures or skips. The Docker acceptance tests verified concurrent runs, Linux renderer sandbox enforcement, and cleanup of detached, TERM-resistant descendants.
- Docker daemon restart and host power-loss recovery remain untested. An unresolved creation or ownership record keeps its admission slot reserved pending reconciliation.

## Architecture and deferred work

- Java 21 and Maven for the runtime, Python 3.12 and uv for Mock Bank and the AI platform, and synthetic data for local development and testing.
- The contracts and deployment assumptions are documented in [architecture](architecture.md) and the [Docker worker guide](../infrastructure/ngwi-worker/README.md).
- The navigation guard covers top-level navigation on designated pages, leaving subresources and separate popups outside its scope.

## Next step

**Step 4.8** awaits approval to start.
