# C19 local observability

The optional stack exports bounded OTLP spans from managed Java and Python processes to the local OpenTelemetry Collector. The collector sends traces to Jaeger and derives call counts and duration histograms for Prometheus using fixed operation names and outcomes. Prometheus also scrapes read-only workflow aggregates and loopback health probes. All six Grafana dashboards are provisioned from the repository.

| Interface | Default address |
| --- | --- |
| Grafana | http://127.0.0.1:13000 |
| Prometheus | http://127.0.0.1:19090 |
| Jaeger | http://127.0.0.1:16686 |
| OTLP HTTP ingest | http://127.0.0.1:14318/v1/traces |

## Lifecycle

Fetch the four digest-pinned images from [the Compose manifest](../infrastructure/observability/compose.yaml) once. Start with `./run.sh up --observability` and inspect `./run.sh status`. Use `./run.sh logs collector` or the other Compose service names for diagnostics. `./run.sh down` stops the observability stack and retains the Prometheus volume. An enabled state directory starts the stack again on managed restart. Use `DEV_OBSERVABILITY=off ./run.sh up` to turn it off. Existing live environments still need their normal live credentials and lifecycle flags.

The first enabled startup checks the ports before binding. Set `C19_GRAFANA_PORT`, `C19_PROMETHEUS_PORT`, `C19_JAEGER_PORT` or `C19_OTLP_PORT` before enabling a profile if a port is occupied. The isolated demo chooses available ports. The services share the existing managed Compose bridge and publish interfaces only on loopback. Grafana provides a local read-only viewer. The stack starts from cached images and starts no external exporters or Grafana plugin downloads.

## Traces and logs

New Bank Connectivity Runtime telemetry uses the `bcr` service and scrape job. Earlier traces and samples remain searchable under their original service and job. A managed upgrade reloads the scrape configuration while retaining the Prometheus volume.

Search Jaeger by service and operation, or by the `repair.operational_id` tag. Follow the links from `script.execute` to Kafka publication and consumption, the incident, the claim and agent processing. HTTP requests from workers carry W3C `traceparent` headers. Kafka records carry context in headers while their payloads and delivery IDs stay intact. Long-lived queue transitions use span links. No span remains open while waiting for a reviewer.

Workflow events write allowlisted JSON to `$DEV_STATE_DIR/telemetry/*.jsonl`. The records include timestamp, severity, service, environment, event, outcome, elapsed milliseconds, trace ID, span ID, and an operational ID or UUID when available. Application loggers keep their existing diagnostics. Telemetry does not capture request bodies, raw URLs, credentials, bank data, HTML, vectors, model inputs, or model outputs.

The application exporters use bounded in-memory queues and short timeouts. They drop telemetry when the receiver is unavailable or the queue is full. Each JSON log file rotates near 2 MiB with one Java or two Python backups. Jaeger retains up to 3,000 traces in memory and loses those traces on restart. Prometheus retention is three days or 256 MB of TSDB blocks, with additional space for the WAL. The Compose memory limits are 192 MiB for the collector, 256 MiB for Jaeger, 384 MiB for Prometheus, and 256 MiB for Grafana.

On 2026-12-22, a `docker stats --no-stream` sample of the running `ngwi-live-c17` monitoring containers during read-only verification recorded the following usage. This is a point-in-time measurement with normal scrapes, without a repair workload or a measurement of application-process overhead.

| Container | CPU | Memory |
| --- | ---: | ---: |
| OpenTelemetry Collector | 0.05% | 37.79 MiB |
| Jaeger | 0.00% | 13.55 MiB |
| Prometheus | 1.33% | 44.49 MiB |
| Grafana | 0.27% | 100.10 MiB |

## Metrics and verification

- Workflow metrics cover executions, Kafka delivery, incidents, jobs, validation, human review, publication, and retries.
- AI metrics cover durable dispatches and recorded tokens, provider outcomes, model and worker span durations, and rolling budget. Reservation figures describe accounting, and provider charges are unavailable.
- RAG panels show retrieved matches, include and exclusion decisions per rendered prompt, and measured embedding and retrieval durations.
- Infrastructure metrics cover scrape availability, worker owner sockets, TCP reachability, HTTP outcomes and latency, connection pool utilization, and the local failure consumer's maximum lag. Socket ownership and TCP reachability are labeled as such.
- Missing samples remain absent. UUIDs, operational IDs, and trace IDs are excluded from metric labels.

Run `./run.sh observability test` for the allowlisted export and outage recovery check. Run `./run.sh demo --observability` to exercise the full deterministic workflow and verify the six dashboards, Kafka links, Java and Python HTTP correlation, metric labels, budget, sanitized logs, and collector recovery. The isolated report contains representative trace IDs and is saved under `.local/bcr-test-*/observability-report.json`.

## Optional Datadog export

The managed profile ships with local exporters only. For a separately authorized Datadog installation, copy `collector.yaml` to a private local path and set `C19_COLLECTOR_CONFIG` to its absolute path on startup. Add an `otlphttp/datadog-agent` exporter targeting the reachable OTLP HTTP endpoint of your privately configured Datadog Agent and add its name to the traces pipeline alongside the local exporters. Use TLS and authenticate the endpoint where appropriate. Keep provider credentials in the external Agent configuration. This integration remains disabled in the repository. [Datadog OTLP ingestion](https://docs.datadoghq.com/opentelemetry/setup/otlp_ingest_in_the_agent/)
