# Infrastructure

## Redis sampling

Run these commands from the repository root to start the local Redis service and opt in to distributed sampling.

```sh
docker compose -f infrastructure/compose.yaml up -d --wait redis
export BCR_RUNTIME_EVIDENCE_ENABLED=true
export BCR_RUNTIME_EVIDENCE_SAMPLER=redis
```

Use the existing [HintSDK setup](../docs/runtime-reference.md#component-5--hintsdk) for the alias key and matching worker image. The default Redis endpoint is `127.0.0.1:6380`. The standalone service is for trusted local development and accepts connections without credentials. Keep it off shared or public networks. Simulators sharing a Redis instance must use the same sampling namespace to coordinate. Use distinct namespaces for independent environments.

Redis uses a persistent volume and AOF with `appendfsync everysec`. It has a 64 MiB `maxmemory` limit and uses `noeviction`. Stop it with `docker compose -f infrastructure/compose.yaml down` to retain the volume.

Run the focused real Redis tests with the service running.

```sh
./mvnw -pl bank-connectivity-runtime -am -Dtest=RedisSnapshotSamplerIT \
  -Dsurefire.failIfNoSpecifiedTests=false -Dbcr.redis.it.port=6380 test
```

The restart and memory-pressure cases require an isolated Compose project. Stop the default local instance first to free its port. These tests recreate the test Redis container and temporarily lower its memory ceiling.

```sh
docker compose -f infrastructure/compose.yaml -p bcr-redis-it-local up -d --wait
./mvnw -pl bank-connectivity-runtime -am -Dtest=RedisSnapshotSamplerIT \
  -Dsurefire.failIfNoSpecifiedTests=false -Dbcr.redis.it.port=6380 \
  -Dbcr.redis.it.compose-project=bcr-redis-it-local test
docker compose -f infrastructure/compose.yaml -p bcr-redis-it-local down --volumes
```
