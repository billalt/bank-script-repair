# Project progress

## Roadmap

- **Component 1 · Project scaffold — complete.** Monorepo structure and local tooling established.
- **Component 2 · Mock Bank — complete.** Synthetic fixtures, signed sessions, two layouts, and runtime layout switching.
- **Component 3 · Java Bank Script — complete.** Shared API, Playwright login and extraction, standalone CLI, structured failures, and end-to-end tests.
- **Component 4 · NGWI Simulator — in progress.** Spring Boot health endpoint, versioned script registry, immutable execution models with strict JSON validation, and the isolated Java worker are complete. Step 4.6.8 is approved. The worker verifies and loads pinned artifacts, exchanges structured results over private IPC, and registers Chromium for cleanup.
- **Later work.** Hint SDK diagnostics, snapshot capture and storage, the LangGraph repair workflow, and the dashboard.

## Approved checkpoint

- Step 4.6.8 implementation commit is `1f7cf6127e3ae4ce1c4330cd9a5da6b7adfabcc8` (“Implement isolated Java worker with verified artifacts and secure IPC”).
- Previously reported regression results were 348 unit tests passed and 67 integration tests passed, including worker integration tests, with zero failures or skips. The documentation update used those results without rerunning tests.
- Component 2 completion recorded 71 passing Mock Bank Python tests with zero warnings. See the [project README](../README.md#validation).

## Architecture and deferred work

- Java 21 and Maven for the runtime, Python 3.12 and uv for Mock Bank and the AI platform, and synthetic data for local development and testing.
- The approved design uses one fresh worker JVM per accepted run, a pinned script bundle, private Unix-domain IPC, bounded concurrency, and an overall monotonic deadline from admission. See [architecture](architecture.md) for the contracts and process boundaries.
- The simulator exposes health only. Admission deadlines, process-group teardown and recovery after supervisor death, and concurrent-run isolation checks remain pending. Chromium sandbox validation targets macOS. The navigation guard covers top-level navigation on designated pages, leaving subresources and separate popups outside its scope.

## Next step

**4.7 — Process Supervision and Deadlines.** Awaiting approval to start.
