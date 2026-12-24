# C13 local patch review and publication

Enable the existing C11.3 and C12 services, then set `INCIDENT_REVIEW_ENABLED=true` in Incident Manager. Configure `INCIDENT_REVIEW_REVIEWERS` as a comma-separated list of `name:token` pairs and set a distinct `INCIDENT_REVIEW_PUBLISHER_TOKEN`. Use unique 32–256 character URL-safe bearer tokens. The authenticated token supplies the reviewer name. The caller cannot send a different identity. Keep validator, repair, review, and publisher credentials separate.

## Review and revalidate

The authenticated review API lives at `/internal/v1/review` on loopback. The CLI reads the individual reviewer credential from `INCIDENT_REVIEWER_TOKEN`.

```sh
python3.12 -B infrastructure/review/review.py list
python3.12 -B infrastructure/review/review.py show "$repair_job"
python3.12 -B infrastructure/review/review.py download "$repair_job" "$patch_file"
python3.12 -B infrastructure/review/review.py revalidate "$repair_job" \
  --run "$reviewed_run" --candidate-hash "$reviewed_candidate_hash" --request "$request_uuid"
python3.12 -B infrastructure/review/review.py approve "$repair_job" \
  --run "$reviewed_run" --candidate-hash "$reviewed_candidate_hash" --comment 'Reviewed against Mock Bank'
```

Take the run ID and candidate hash from the review you actually inspected. After revalidation, inspect the result and use the new run ID. `show` includes the candidate's complete diff, affected paths and file hashes, source commit and manifest, incident details, investigation findings, both evidence journals, current and previous C12 reports, and the review and publication status. A new candidate first enters C12 through the validation submission API. [C12 runbook](../validation/README.md)

For a dashboard client, authenticate each request with the viewer's bearer token. These are the relative routes and payloads under the review API.

- `GET /` lists up to 100 current, successfully validated candidates awaiting a decision. Use the base URL without the trailing slash.
- `GET /{job}` returns the review. Its `validation` object includes the run ID, state, attempt, completed stages, and final report. Poll this route during revalidation.
- `GET /{job}/patch` downloads the exact patch with `X-Patch-SHA256` and `X-Source-Commit` headers.
- `POST /{job}/revalidate` accepts `{"request":"<new UUID>","run":"<reviewed run UUID>","candidateHash":"<reviewed hash>"}`. Reuse both UUIDs for an identical retry.
- `POST /{job}/decision` accepts `{"decision":"APPROVE","run":"<reviewed run UUID>","candidateHash":"<reviewed hash>","comment":"Optional"}`. For a GitHub approval also send `"publicationMode":"GITHUB"` and `"publicationRepository":"OWNER/REPO"` matching the server's configuration. Use `REJECT` for rejection. Omit an unused comment.
- `POST /{job}/revision` accepts a new `request` UUID, the original `candidateHash`, a `summary`, a unified `diff`, and `files` with `path`, `originalSha256`, and `candidateSha256` for each existing Java file. It creates a distinct candidate and queues fresh validation under the original profile. The original candidate and its decision stay intact.
- `POST /{job}/publication/retry` requeues a failed publication after rechecking the approval and latest report. A conflict returns HTTP 409 and leaves the decision unchanged.

For example, read a candidate with the reviewer credential already in the environment.

```sh
curl --fail --silent --show-error \
  -H "Authorization: Bearer $INCIDENT_REVIEWER_TOKEN" \
  "http://127.0.0.1:8083/internal/v1/review/$repair_job"
```

## Review a downloaded patch in an IDE

Use the candidate's pinned Git commit and do the work in a disposable clone. Compare the printed SHA-256 to the candidate's patch hash before applying. Inspect and run only patches you trust on your host. Use C12 for an isolated execution.

```sh
scratch="$(mktemp -d)/source"
git clone --no-local --no-checkout /path/to/trusted/checkout "$scratch"
git -C "$scratch" checkout --detach "$reviewed_source_commit"
shasum -a 256 "$patch_file"
git -C "$scratch" apply --check "$patch_file"
git -C "$scratch" apply "$patch_file"
git -C "$scratch" diff --check
```

Open the clone in your IDE. Start the local synthetic Mock Bank on its default V1 layout and select Java 21 before running the relevant integration tests. The C12 revalidation endpoint also runs the changed target scenario, the independent record oracle, and preservation checks.

```sh
cd "$scratch"
MOCK_BANK_IT_BASE_URL=http://127.0.0.1:8081 ./mvnw \
  -pl bank-scripts/mock-bank-v1 -am -Pmock-bank-it verify
```

[Mock Bank setup](../../mock-bank/README.md) · [Script integration tests](../../bank-scripts/mock-bank-v1/README.md)

## Publish an approved candidate

Run the publisher as a separate local process with its own Incident Manager token. Local demonstration mode writes only to a disposable bare Git repository and uses a file-backed fake PR adapter.

```sh
python3.12 -B infrastructure/review/publisher.py --once \
  --manifests /path/to/source-manifests --local-remote /tmp/disposable.git \
  --fake-pr-store /tmp/disposable-pulls.json
```

For managed configuration and reviewer instructions, see the [GitHub publication runbook](../../docs/local-interactive-runbook.md#publish-rep000000005-after-authorization). A standalone GitHub publisher uses the same repository in both the service and the approval. Set `INCIDENT_REVIEW_PUBLICATION_MODE=GITHUB` and `INCIDENT_REVIEW_PUBLICATION_REPOSITORY=OWNER/REPO` for Incident Manager, then run the publisher with its separate loopback credential.

```sh
python3.12 -B infrastructure/review/publisher.py --once \
  --manifests /path/to/source-manifests --publication-mode GITHUB \
  --github-repository OWNER/REPO --github-token-file /path/to/private-token
```

GitHub main must contain the pinned source revision. The publisher creates the exact base `repair-base/<source revision>` and one deterministic commit at `repair/<job UUID>`. It refuses conflicting ref tips and reconciles a prior PR by its branch, exact head and base, and candidate marker. A lost HTTP response can be retried through the same approval and destination. GitHub repository policy or a denied token can still block publication. [GitHub pull-request API](https://docs.github.com/en/rest/pulls/pulls)

## Offline checks

The focused tests use disposable bare Git repositories and mocked GitHub HTTP. The integration test runs the transaction workflow, independent validation and reviewer approval against an isolated managed PostgreSQL stack, advances a disposable main branch and checks recovery from a lost mocked GitHub response. The regular transaction test continues to exercise the simulated publisher.

```sh
./run.sh publication test
./run.sh publication integration-test
./run.sh transactions test
```
