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

Every request requires a loopback client and a bearer token. JSON requests use UTF-8. All paths start with `/internal/v1/snapshots`.

- `POST` on the base path submits one observation. The object contains `run` (run ID, bank ID, script version, artifact revision and digest), `observationNo`, `observedAt` (ISO-8601), `operation`, `pageRole`, `outcome`, `projection`, and `structuralSha256`. Keep the original observation number on retry. HTTP 200 acknowledges verified object bytes and committed metadata. HTTP 409 means the identity already refers to different evidence. HTTP 503 allows a bounded retry with the same identity.
- `GET /baseline` accepts `bankId`, `scriptVersion`, `artifactDigest`, `operation`, `pageRole`, and ISO-8601 `before`. It returns metadata for the latest matching success strictly before that instant.
- `GET /{runId}/{observationNo}` returns exact observation metadata.
- `GET /{runId}/{observationNo}/html` returns hash-verified bytes as an attachment with caching and MIME sniffing disabled.
- `GET /orphans?limit=100` reports unreferenced canonical objects from one object-list page. Pass the opaque `nextCursor` as `cursor`, including after an empty page. The default grace period is one hour (`snapshot.orphan-grace`). Reports are advisory during concurrent writes. The service never deletes objects.

An optional, distinct `SNAPSHOT_EVIDENCE_READ_TOKEN` grants GET access to baseline and exact observation metadata and HTML. It grants no ingestion or orphan-report access. For this credential, HTTP 404 means missing evidence, 422 means failed integrity checks, and 503 means temporary storage failure. The original token retains the existing download status behavior.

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

With no delivery mode configured, the in-process handoff remains the default. In storage mode the simulator replays published entries with their original IDs. Timeouts and retryable responses use exponential backoff with jitter. Permanent responses move files to the `.rejected` suffix until the same retention limit. Queue pressure and expired unsent files can drop evidence. Banking outcomes remain independent of storage. A storage acknowledgment starts the success cooldown only while the original reservation is still live.

To include the worker-to-storage case in the simulator's [Docker acceptance tests](../infrastructure/ngwi-worker/README.md#docker-acceptance-tests), supply `NGWI_STORAGE_IT_ENDPOINT`, `SNAPSHOT_API_TOKEN`, and the running Redis port in `NGWI_STORAGE_IT_REDIS_PORT` (defaults to 6380). Use an isolated storage database and bucket for acceptance runs.

## Kafka intake and outbox

Set `SNAPSHOT_KAFKA_ENABLED=true` and `SNAPSHOT_KAFKA_BOOTSTRAP` to enable Kafka ingestion and publishing. The local `dev.sh up` stack provisions all four versioned topics. Kafka ingestion records a metadata-only event in the same PostgreSQL transaction as the observation. The publisher sends a stored receipt for success or a failure-stored event for failure. An unchanged HTTP submission still follows the private HTTP contract.

Deduplicate output by `eventId`. If acknowledgment is uncertain or the publisher exits before updating PostgreSQL, another attempt can publish the same event. Sent rows serve as the replay ledger. Monitor Snapshot Service warnings about unpublished failure events older than one minute. Unsent rows remain in PostgreSQL until publication succeeds.

### Simulator disk fallback

Configure a shared Redis receipt group for replicas that use the same sampling namespace and cooldown. Give each simulator process a separate private spool directory. Use a local POSIX filesystem with atomic rename and directory sync.

```properties
ngwi.runtime.evidence.enabled=true
ngwi.runtime.evidence.sampler=redis
ngwi.runtime.evidence.delivery=kafka
ngwi.runtime.evidence.kafka.bootstrap-servers=127.0.0.1:19092
ngwi.runtime.evidence.kafka.receipt-group=ngwi-snapshot-receipts-local
ngwi.runtime.evidence.kafka.spool.directory=.local/ngwi-kafka-spool
ngwi.runtime.evidence.kafka.spool.max-bytes=268435456
ngwi.runtime.evidence.kafka.spool.max-files=4096
ngwi.runtime.evidence.kafka.spool.retention=24h
```

Omit the spool settings for memory-only Kafka delivery. Persist the spool directory across restarts if you need recovery. It prioritizes failures on replay and can discard pending successes to admit failures under pressure. An interrupted process can lose records that have yet to reach Kafka or a synced spool file. Kafka acknowledgment removes the spool file. A matching durable-storage receipt starts the cooldown only while its original Redis reservation still owns the lease.

### DLQ redrive

Use a restricted operator identity with read access to the observed DLQ and read/write access to the observation topic. For authenticated Kafka, point `SNAPSHOT_REDRIVE_KAFKA_CONFIG` to a private Java properties file containing client authentication and TLS settings. The command uses `SNAPSHOT_KAFKA_BOOTSTRAP` for the default broker and `SNAPSHOT_TRUSTED_SELECTORS` for the same reviewed selector list as ingestion. If the service overrides its input or DLQ topic, use the corresponding `SNAPSHOT_KAFKA_OBSERVED_TOPIC` or `SNAPSHOT_KAFKA_DLQ_TOPIC` value for the command too.

```sh
java -jar snapshot-service/target/snapshot-service-0.1.0-SNAPSHOT.jar redrive "$DLQ_PARTITION" "$DLQ_OFFSET"
```

The arguments identify a record in the DLQ. Redrive verifies the exact retained source record and its SHA-256, reruns snapshot validation, and preserves the original observation identity. A successful exit confirms Kafka acknowledgment. Check the stored observation or the DLQ to confirm the ingestion result. Unavailable or invalid records exit with an error and no publication. Resolve the rejection cause before replaying. Repeating a redrive after an uncertain acknowledgment can create another Kafka record with the same identity.

### Kafka acceptance tests

Run the service tests against isolated Kafka, PostgreSQL, and MinIO fixtures. Use the same database and S3 settings as focused storage acceptance, plus `SNAPSHOT_KAFKA_BOOTSTRAP`. The tests create disposable buckets and input topics and exercise outbox retry, lease recovery, idempotent ingestion, and redrive after a selector policy change.

```sh
SNAPSHOT_KAFKA_IT=true SNAPSHOT_STORAGE_IT=true ./mvnw -pl snapshot-service -am -Pdocker-it verify \
  -Dit.test=SnapshotKafkaIT,SnapshotStorageIT -Dfailsafe.failIfNoSpecifiedTests=false
```

The [Docker acceptance suite](../infrastructure/ngwi-worker/README.md#docker-acceptance-tests) also covers the simulator spool and Redis cooldown through a running Kafka-enabled Snapshot Service. Supply `NGWI_STORAGE_IT_ENDPOINT` and `SNAPSHOT_API_TOKEN` for that service and pass `-Dngwi.kafka.worker.it.bootstrap` for its Kafka broker and `-Dngwi.redis.it.port` for the isolated test Redis. Give the synthetic receipt tests (`ngwi.kafka.it.bootstrap`) a separate broker so the service's real receipts cannot satisfy them.

## Production operations

Use a deployment-specific Kafka bootstrap address and provision the topics and groups ahead of time. Configure authenticated TLS on the producer, consumer, and redrive clients. Keep hostname verification enabled. For Snapshot Service, set Kafka client options in a private Spring configuration file. For example:

```properties
spring.kafka.properties[security.protocol]=SASL_SSL
spring.kafka.properties[sasl.mechanism]=SCRAM-SHA-512
spring.kafka.properties[sasl.jaas.config]=${SNAPSHOT_KAFKA_JAAS_CONFIG}
spring.kafka.properties[ssl.truststore.location]=/run/secrets/kafka-truststore.p12
spring.kafka.properties[ssl.truststore.type]=PKCS12
spring.kafka.properties[ssl.truststore.password]=${SNAPSHOT_KAFKA_TRUSTSTORE_PASSWORD}
```

For NGWI, set the corresponding keys in `ngwi.runtime.evidence.kafka.security-properties` using brackets around each Kafka key, such as `ngwi.runtime.evidence.kafka.security-properties[security.protocol]=SASL_SSL`. Give redrive its own private properties file. Mount trust material and inject credentials into the host service process from secret storage. Keep these out of command-line arguments, worker containers, snapshot files, and source control. The local Kafka and Redis Compose services use loopback plaintext. Deploy the standalone Redis sampler over a trusted private connection. Redis TLS and AUTH are outside the sampler's current configuration.

Give application identities the following Kafka permissions. Grant topic `Describe` as needed by the broker and grant cluster `IdempotentWrite` for the idempotent producer identities when required by its ACL policy. Provisioning and retention changes belong to the broker administrator. [Kafka authorization reference](https://kafka.apache.org/42/security/authorization-and-acls/)

- **NGWI** writes the observed topic and reads the stored topic with its receipt group.
- **Snapshot Service** reads the observed topic with its ingestion group and writes the stored, failure-stored, and DLQ topics.
- **Redrive operator** reads the DLQ and observed topics and writes the observed topic. Redrive uses direct assignment, so it requires no application consumer-group permission.
- **Monitoring** reads topic metadata, end offsets, and the two groups' committed offsets using a separate read-only principal. Restrict access to original observation payloads and to source coordinates on the DLQ.

Monitor lag and oldest unconsumed age by partition for the ingestion and receipt groups. Alert on persistent lag, a failing listener, growth in the DLQ rate, or remaining input retention below the recovery window. Monitor PostgreSQL connection-pool wait, transaction failures, table and index growth, MinIO request failures and write latency, Redis command latency, memory, evictions and rejected writes, and per-host spool bytes, files, oldest file age, and free disk. The Snapshot Service warns when a failure outbox row remains unpublished for more than a minute. For aggregate state, query PostgreSQL with a read-only principal:

```sql
SELECT topic, count(*), now() - min(created_at) AS oldest_pending
FROM snapshot_outbox
WHERE sent_at IS NULL
GROUP BY topic;
```

NGWI registers `ngwi.snapshot.kafka.queue.depth`, `ngwi.snapshot.kafka.dropped`, and `ngwi.snapshot.kafka.unconfirmed`. The latter counts send attempts whose acknowledgment was uncertain. A later replay can still succeed. To collect these through Actuator, explicitly enable `management.endpoint.metrics.access=read-only` and include `metrics` in `management.endpoints.web.exposure.include` on a private, access-controlled interface. The default exposure is health only. Alert on sustained queue saturation, increasing drop counts, and spool occupancy approaching either limit. Keep separate gauges for the file count and the byte count.

The Kafka ingestion listener processes one record per poll and advances its offset after the storage transaction or DLQ acknowledgment. A retryable failure backs off for two to four seconds before redelivery. NGWI uses a bounded sender pool and a 64-record default queue. The outbox claims one row at a time with a 30-second lease, waits at most 11 seconds for publication acknowledgment after the send call, and delays a failed claim for five seconds. These limits bound individual attempts. Kafka and PostgreSQL can still retain an accumulating backlog when downstream capacity stays below the incoming rate.

The measured [Gate 4 results](../docs/architecture.md#gate-4-measurements) separate throughput testing from the TLS and ACL functional checks. Choose Kafka retention from expected lag and traffic skew, and compare the oldest outstanding record with the replay window.

During a dependency outage, restore Kafka, PostgreSQL, or MinIO and watch committed lag and unsent outbox age fall. Keep the simulator's spool on its original writable volume across a restart. Let existing leases expire if Redis becomes unavailable. Kafka receipt replay can settle a live lease after Redis returns. If a committed input offset is older than Kafka's earliest retained offset, ingestion stops. Record the gap, recover retained source data from a restricted authoritative copy if available, and explicitly choose the restart offset with the consumer stopped. Redrive refuses expired source offsets and never advances an application group. Keep sent outbox rows for the supported replay window. Capacity-plan their growth until a cleanup policy preserves the event-ID ledger.
