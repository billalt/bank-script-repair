# Snapshot service

The Java 21 / Spring Boot 4.2 service stores sanitized HintSDK evidence. PostgreSQL holds observation metadata and MinIO holds canonical HTML. The simulator can deliver evidence asynchronously when storage mode is enabled.

## Local startup

Supply `SNAPSHOT_DB_USER`, `SNAPSHOT_DB_PASSWORD`, `SNAPSHOT_MINIO_ROOT_USER`, and `SNAPSHOT_MINIO_ROOT_PASSWORD` in the shell or in an ignored environment file. Run Compose from the repository root.

```sh
docker compose -f infrastructure/compose.storage.yaml up -d --wait
```

PostgreSQL listens on `127.0.0.1:5433`, MinIO S3 on `127.0.0.1:9000`, and the MinIO console on `127.0.0.1:9001`. The optional Compose settings `SNAPSHOT_DB_PORT`, `SNAPSHOT_MINIO_PORT`, and `SNAPSHOT_MINIO_CONSOLE_PORT` change published ports. Both services use named volumes. Each image is pinned by digest.

Create a private bucket called `ngwi-snapshots` or set `SNAPSHOT_S3_BUCKET` to a provisioned bucket. Configure `SNAPSHOT_S3_ACCESS_KEY` and `SNAPSHOT_S3_SECRET_KEY` for a service principal with bucket listing and object read/write permissions. Keep deletion with a separate administrative principal. Set `SNAPSHOT_API_TOKEN` to a private URL-safe random token of 32–256 characters. Set `SNAPSHOT_TRUSTED_SELECTORS` to a comma-separated list of reviewed static selector literals that match the capture policy. By default, only aliases and empty attributes are accepted. The service requires no HintSDK alias key.

```sh
./mvnw -pl snapshot-service -am -DskipTests package
java -jar snapshot-service/target/snapshot-service-0.1.0-SNAPSHOT.jar
```

The service binds to `127.0.0.1:8082`. Override storage endpoints with `SNAPSHOT_DB_URL` or `SNAPSHOT_S3_ENDPOINT` when needed. Flyway creates and validates the PostgreSQL schema on startup.

The Compose MinIO image is a third-party, source-built AGPLv3 Community release pinned to the upstream October 2025 security release. It runs without a paid license and is intended for isolated local testing with synthetic evidence. Upstream Community is archived, and this pin provides no assurance of future security updates. Production deployment requires an approved supported build. [MinIO upstream releases](https://github.com/minio/minio/releases), [image build and provenance](https://github.com/golithus/minio-builds/releases)

## Private API

Every request requires a loopback client and the bearer token. JSON requests use UTF-8. All paths start with `/internal/v1/snapshots`.

- `POST` on the base path submits one observation. The object contains `run` (run ID, bank ID, script version, artifact revision and digest), `observationNo`, `observedAt` (ISO-8601), `operation`, `pageRole`, `outcome`, `projection`, and `structuralSha256`. Keep the original observation number on retry. HTTP 200 acknowledges verified object bytes and committed metadata. HTTP 409 means the identity already refers to different evidence. HTTP 503 allows a bounded retry with the same identity.
- `GET /baseline` accepts `bankId`, `scriptVersion`, `artifactDigest`, `operation`, `pageRole`, and ISO-8601 `before`. It returns metadata for the latest matching success strictly before that instant.
- `GET /{runId}/{observationNo}/html` returns hash-verified bytes as an attachment with caching and MIME sniffing disabled.
- `GET /orphans?limit=100` reports unreferenced canonical objects from one object-list page. Pass the opaque `nextCursor` as `cursor`, including after an empty page. The default grace period is one hour (`snapshot.orphan-grace`). Reports are advisory during concurrent writes. The service never deletes objects.

Request bodies are capped at 512 KiB, and rendered snapshots at 128 KiB. The storage clients have finite connection and operation timeouts. A failure between object write and metadata commit can leave an orphan. Submitting the same observation again reuses the verified object, or repairs a missing object from valid evidence. Independent stores can lose data independently through operator error or volume loss.

## Focused acceptance

Use an isolated Compose project and supply its database and S3 credentials and endpoint to the test process. The test requires bucket creation and deletion rights for its unique disposable bucket. On the local test stack, use the temporary MinIO root credentials for this test only.

```sh
export SNAPSHOT_STORAGE_IT=true
./mvnw -pl snapshot-service -am -Dtest=SnapshotStorageIT,HtmlSnapshotCollectorTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

## Simulator delivery

Enable snapshot evidence in the simulator as usual, then add these settings to the ignored local NGWI configuration. Supply the same token to both services from private configuration and use the same trusted selector list. The storage endpoint must use a literal loopback address. Use a dedicated spool path on a local POSIX filesystem that supports atomic rename and directory sync.

```properties
ngwi.runtime.evidence.delivery=storage
ngwi.runtime.evidence.storage.directory=.local/ngwi-snapshot-spool
ngwi.runtime.evidence.storage.endpoint=http://127.0.0.1:8082/internal/v1/snapshots
ngwi.runtime.evidence.storage.token=${SNAPSHOT_API_TOKEN}
ngwi.runtime.evidence.storage.max-bytes=268435456
ngwi.runtime.evidence.storage.retention=24h
ngwi.runtime.evidence.storage.queue-capacity=16
ngwi.runtime.evidence.storage.senders=2
ngwi.runtime.evidence.storage.request-timeout=12s
```

Without `delivery=storage`, the in-process handoff remains the default. In storage mode the simulator replays published entries with their original IDs. Timeouts and retryable responses use exponential backoff with jitter. Permanent responses move files to the `.rejected` suffix until the same retention limit. Queue pressure and expired unsent files can drop evidence. Banking outcomes remain independent of storage. A storage acknowledgment starts the success cooldown only while the original reservation is still live.

To include the worker-to-storage case in the simulator's [Docker acceptance tests](../infrastructure/ngwi-worker/README.md#docker-acceptance-tests), supply `NGWI_STORAGE_IT_ENDPOINT`, `SNAPSHOT_API_TOKEN`, and the running Redis port in `NGWI_STORAGE_IT_REDIS_PORT` (defaults to 6380). Use an isolated storage database and bucket for acceptance runs.
