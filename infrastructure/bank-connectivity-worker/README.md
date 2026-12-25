# Docker worker

The Bank Connectivity Runtime uses an operator-controlled Docker endpoint on a Unix socket. Build the pinned Linux ARM64 image from the repository root. The Maven package phase prepares the Dockerfile, worker JAR, and runtime dependencies in `bank-connectivity-worker/target/docker/`.

```sh
./mvnw -pl bank-connectivity-worker -am -Pdocker-worker -DskipTests clean package
docker build --platform linux/arm64 --iidfile bank-connectivity-worker/target/docker/image.id bank-connectivity-worker/target/docker
docker network create bank-connectivity-worker
```

## Configure the runtime HTTP API

Supply the following Spring Boot properties from local configuration and process environment. Keep credentials outside Git. The server (including the built-in health endpoint) binds to `127.0.0.1:8080` by default.

```properties
bcr.catalog-path=/absolute/path/to/catalog.json
bcr.artifact-root=/absolute/path/to/artifacts
bcr.runtime.docker-executable=/absolute/path/to/docker
bcr.runtime.docker-socket=/absolute/path/to/docker.sock
bcr.runtime.seccomp-profile=/absolute/path/to/seccomp.json
bcr.runtime.network=bank-connectivity-worker
bcr.runtime.image-id=sha256:<image-id-from-the-build>
bcr.runtime.journal-directory=/absolute/path/to/private-journal
bcr.banks.mock-bank.base-uri=https://mock-bank.example.test:8081
bcr.banks.mock-bank.username=${BCR_BANK_USERNAME}
bcr.banks.mock-bank.password=${BCR_BANK_PASSWORD}
bcr.banks.mock-bank.launch-timeout=15s
bcr.banks.mock-bank.navigation-timeout=15s
bcr.banks.mock-bank.selector-timeout=5s
```

The runtime defaults to two concurrent runs with a 45-second execution deadline and an eight-second cleanup budget. Each container defaults to 1536 MiB of memory with no additional swap, two CPUs, 256 PIDs, and 128 MiB of private shared memory. Override runtime settings with `bcr.runtime.capacity`, `execution-timeout`, and `cleanup-timeout` under `bcr.runtime`. To supply container overrides, set all four properties under `bcr.runtime.resources`: `memory-mi-b`, `cpus`, `pids`, and `shared-memory-mi-b`.

Memory must be at least 6 MiB. The PID and shared-memory limits must be positive, and shared memory cannot exceed the memory limit. Use CPU quotas from 0.01 to the number of CPUs available to the engine, with at most five decimal places of precision. The simulator closes its supervisor at shutdown.

Example requests, using server-side credentials for the configured bank:

```sh
curl -fsS http://127.0.0.1:8080/api/v1/scripts
curl -i -H 'Content-Type: application/json' -d '{"bankId":"mock-bank"}' http://127.0.0.1:8080/api/v1/runs
```

The seccomp file is the Playwright v1.65.1 profile with an ARM64-only `chroot` exception required by Chromium inside its user namespace. The outer container drops every capability and uses a non-root user. Avoid replacing the profile with an unconfined profile.

## Docker acceptance tests

Use a verified Mock Bank V1 bundle including its Playwright runtime JARs. Serve a dedicated synthetic Mock Bank instance over HTTPS at a URL reachable from the configured Docker network. The tests switch that same instance to layout V2 and restore V1 through its loopback-only admin endpoint. If it uses a test CA, build a test-only image derived from the worker image that trusts the public test CA through `NODE_EXTRA_CA_CERTS`. Set `BCR_DOCKER_IT_BANK_CA` to the public CA certificate for the Java admin client when the loopback HTTPS endpoint uses that CA. Do not copy any signing keys into the image. Leave a renderer observation window during the initial GET to `/login` so the sandbox test can inspect its kernel status.

Run the acceptance profile with the paths and settings for your test deployment.

```sh
export BCR_DOCKER_IT_CLI=/absolute/path/to/docker
export BCR_DOCKER_IT_SOCKET=/absolute/path/to/docker.sock
export BCR_DOCKER_IT_SECCOMP="$PWD/infrastructure/bank-connectivity-worker/seccomp.json"
export BCR_DOCKER_IT_NETWORK=bank-connectivity-worker
export BCR_DOCKER_IT_IMAGE="$(cat bank-connectivity-worker/target/docker/image.id)"
export BCR_DOCKER_IT_BUNDLE=/absolute/path/to/published/mock-bank-bundle
export BCR_DOCKER_IT_BANK_URL=https://mock-bank.example.test:8081
export BCR_DOCKER_IT_BANK_ADMIN_URL=https://127.0.0.1:8081
./mvnw -pl bank-connectivity-runtime -am -Pdocker-it verify
```
