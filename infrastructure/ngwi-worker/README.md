# Docker worker

The simulator uses an operator-controlled Docker endpoint on a Unix socket. Build the pinned Linux ARM64 image from the repository root. The build context contains only the worker JAR, its runtime dependencies, and the Dockerfile.

```sh
./mvnw -pl ngwi-worker -am -Pdocker-worker -DskipTests clean package
cp infrastructure/ngwi-worker/Dockerfile ngwi-worker/target/docker/
cp ngwi-worker/target/ngwi-worker-0.1.0-SNAPSHOT.jar ngwi-worker/target/docker/ngwi-worker.jar
docker build --platform linux/arm64 --iidfile ngwi-worker/target/docker/image.id ngwi-worker/target/docker
docker network create ngwi-worker
```

Construct `RunSupervisor` with the local catalog registry and a `Configuration` containing the absolute Docker CLI path, Unix socket path, seccomp profile path, dedicated bridge network name, full image ID from `image.id`, and a private local journal directory. Set the execution and cleanup budgets. Admission defaults to two concurrent runs, and each container defaults to 1536 MiB of memory with no additional swap, two CPUs, 256 PIDs, and 128 MiB of private shared memory. To override them, pass a positive capacity and `new RunSupervisor.ResourceLimits(memoryMiB, cpus, pids, sharedMemoryMiB)` to `Configuration`. The `run` method takes a catalog request and a trusted bank configuration. Close the supervisor at application shutdown. No HTTP execution route is provided.

Memory must be at least 6 MiB. The PID and shared-memory limits must be positive, and shared memory cannot exceed the memory limit. Use a `BigDecimal` for CPU quotas from 0.01 to the number of CPUs available to the engine, with at most five decimal places of precision.

The seccomp file is the Playwright v1.65.1 profile with an ARM64-only `chroot` exception required by Chromium inside its user namespace. The outer container drops every capability and uses a non-root user. Avoid replacing the profile with an unconfined profile.

## Docker acceptance tests

Use a verified Mock Bank V1 bundle including its Playwright runtime JARs. Serve the synthetic Mock Bank over HTTPS at a URL reachable from the configured Docker network. If it uses a test CA, build a test-only image derived from the worker image that trusts the public test CA through `NODE_EXTRA_CA_CERTS`. Do not copy any signing keys into the image. Leave a renderer observation window during the initial GET to `/login` so the sandbox test can inspect its kernel status.

Run the acceptance profile with the paths and settings for your test deployment.

```sh
export NGWI_DOCKER_IT_CLI=/absolute/path/to/docker
export NGWI_DOCKER_IT_SOCKET=/absolute/path/to/docker.sock
export NGWI_DOCKER_IT_SECCOMP="$PWD/infrastructure/ngwi-worker/seccomp.json"
export NGWI_DOCKER_IT_NETWORK=ngwi-worker
export NGWI_DOCKER_IT_IMAGE="$(cat ngwi-worker/target/docker/image.id)"
export NGWI_DOCKER_IT_BUNDLE=/absolute/path/to/published/mock-bank-bundle
export NGWI_DOCKER_IT_BANK_URL=https://mock-bank.example.test:8081
./mvnw -pl ngwi-simulator -am -Pdocker-it verify
```
