# C12 local patch validation

C12 accepts a persisted C11.3 candidate through Incident Manager. Configure the existing synthetic investigation and Java repair services with their release catalog and source manifest directory. Enable `INCIDENT_VALIDATION_ENABLED=true` and set a distinct `INCIDENT_VALIDATION_WORKER_TOKEN`. Keep the operator and repair-worker tokens separate. Run Incident Manager on loopback.

The operator posts `{"profile":"SELECTOR"}`, `{"profile":"MULTI_FILE"}`, `{"profile":"PAGINATION"}`, or `{"profile":"ACCOUNTS"}` to `/internal/v1/validation/{repairJob}/submit` and reads `/internal/v1/validation/{repairJob}/status`. The trusted operator selects the scenario. Repeated submission of the same candidate and profile returns the existing job. The worker credential only claims and finalizes validation work. A successful final report sets `approvalEligible`.

Build the two local images from the repository root. `bank-connectivity-worker:base` is the existing local Java/Playwright worker image. Pass a compatible installed image with `--build-arg WORKER_IMAGE=...` when needed. The trusted image preparation can fetch locked Mock Bank dependencies and Maven artifacts. Candidate execution uses the already-built images and Maven's offline mode.

```sh
docker build -f infrastructure/validation/MockBank.Dockerfile -t c12-mock-bank:local .
docker build -f infrastructure/validation/Java.Dockerfile -t c12-java:local .
python3.12 -B infrastructure/validation/worker.py --manifests /path/to/source-manifests
```

Set the worker credential in the invoking environment. The default checkout is this repository. Use `--repo` for a trusted local clone and `--repository` for the repository name recorded in the attestation. Each candidate's commit must exist locally. Validation supports the existing Java files under `bank-scripts/mock-bank-v1/src/main/java` and `src/test/java`. Use `--once` for a single claim. The worker needs access to the local Docker daemon. The candidate and bank containers receive no Docker socket or host credentials.

The independent oracle reads the trusted Mock Bank fixture data outside the candidate workspace and compares complete records and exact amounts. The expanded preservation profile checks account and transaction variation. The profiles also check wrong credentials and the existing failure on the intermediate transaction page. Candidate test changes cannot change the fixture server or oracle. The worker logs only bounded status codes and the completed stages. Temporary files and containers are removed at the end of each attempt. The containers also have a lifetime limit. An expired lease can be claimed once more, and stale reports cannot replace a newer result.

Run the focused local worker tests with `python3.12 -B -m unittest discover -s infrastructure/validation/tests`. The fixtures in that directory build offline C11.3-shaped patches from the pinned V1 source. This worker uses no LLM.


### Reviewed selector validation

The selector profile binds the reviewed companion to the original integration-test file digest. Current application-only candidates carry the profile digest and a composite diff. The worker verifies the companion, the canonical application diff digest, and the trusted fixture bytes. The same composite is shown to the reviewer and passed to the simulated publisher.

The original workspace is used for failure reproduction. The changed workspace runs the selector-only overlay and a separate native V2 login fixture. Verification requires fresh module-specific reports with all named cases executed and no skips. Native V2 downstream extraction is outside the login repair scope. The original host oracle still verifies exact records, expanded preservation, invalid credentials, and the downstream failure.

Run `./run.sh validation reference <pinned-manifest> <java-image>` with the attested manifest and prepared Java image to run the reference control in isolation. Run `./run.sh validation test` for report and profile regressions. Neither command invokes a model.


The managed worker also accepts the reviewed `ACCOUNTS` profile for a verified accounts candidate. It binds the application diff and supplemental manifest, checks the unchanged pinned login integration tests, and verifies exact default and expanded records across the original and new accounts layouts. Run `./run.sh accounts test` for the full offline regression. The legacy selector validator retains its original digest and profile.

`TRANSACTIONS` uses the same fenced queue and nine stages for a digest-bound transaction extractor candidate. The sandbox reproduces the original table mismatch, checks the reviewed fixture and immutable Java source, and verifies exact default, expanded and empty records. It also checks existing login, accounts and navigation behavior and rejects ambiguous tables, malformed amounts, duplicate transaction IDs and wrong-account results. Run `./run.sh transactions test` for the complete offline workflow.
