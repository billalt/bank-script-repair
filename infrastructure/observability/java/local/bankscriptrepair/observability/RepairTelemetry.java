package local.bankscriptrepair.observability;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

/** The telemetry boundary accepts identifiers and finite classifications only. */
public final class RepairTelemetry {
    private static final String SERVICE = setting("C19_SERVICE", "java");
    private static final String ENVIRONMENT = setting("C19_ENVIRONMENT", "local");
    private static final String ENDPOINT = System.getenv("C19_ENDPOINT");
    private static final boolean ENABLED = ENDPOINT != null && ENDPOINT.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}");
    private static final ThreadLocal<Span> CURRENT = new ThreadLocal<>();
    private record Event(String span, String log) {}
    private static final ArrayBlockingQueue<Event> EXPORT = new ArrayBlockingQueue<>(256);
    private static final Span DISABLED = new Span();

    static {
        if (ENABLED) Thread.ofVirtual().name("repair-telemetry").start(RepairTelemetry::export);
    }

    private RepairTelemetry() {}

    public static boolean enabled() { return ENABLED; }

    public record Context(String trace, String span) {
        public String header() { return "00-" + trace + "-" + span + "-01"; }
    }

    public static Context parse(String value) {
        if (value == null || !value.matches("00-[a-f0-9]{32}-[a-f0-9]{16}-0[01]")) return null;
        String trace = value.substring(3, 35), span = value.substring(36, 52);
        return trace.equals("0".repeat(32)) || span.equals("0".repeat(16)) ? null : new Context(trace, span);
    }

    public static Context anchor(String kind, UUID id) {
        if (!ENABLED || id == null) return null;
        String trace = id.toString().replace("-", "");
        var seed = (kind + ":" + id).getBytes(StandardCharsets.US_ASCII);
        return new Context(trace, UUID.nameUUIDFromBytes(seed).toString().replace("-", "").substring(0, 16));
    }

    public static String header() {
        var span = CURRENT.get();
        return span == null ? null : span.context.header();
    }

    public static Span span(String name) { return start(name, null, null, null); }

    public static Span server(String name, String header) { return start(name, parse(header), null, null); }

    public static Span linked(String name, Context link) { return start(name, null, null, link); }

    public static Span anchorSpan(String name, String kind, UUID id, Context link) {
        return start(name, null, anchor(kind, id), link);
    }

    private static Span start(String name, Context parent, Context own, Context link) {
        if (!ENABLED || !name.matches("[a-z][a-z0-9_.-]{0,63}")) return DISABLED;
        var previous = CURRENT.get();
        if (link == null && own == null && parent == null && previous != null) parent = previous.context;
        if (link == null && own != null && previous != null) link = previous.context;
        var context = own != null ? own : new Context(parent == null ? random() : parent.trace(), random().substring(0, 16));
        var span = new Span(name, context, parent, previous, link);
        CURRENT.set(span);
        return span;
    }

    private static String random() { return UUID.randomUUID().toString().replace("-", ""); }

    public static final class Span implements AutoCloseable {
        private final String name;
        private final Context context, parent, link;
        private final Span previous;
        private final long started;
        private final long tick;
        private String id, entity;
        private String outcome = "ok";

        private Span() {
            name = null;
            context = parent = link = null;
            previous = null;
            started = tick = 0;
        }

        private Span(String name, Context context, Context parent, Span previous, Context link) {
            this.name = name;
            this.context = context;
            this.parent = parent;
            this.link = link;
            this.previous = previous;
            this.started = Instant.now().toEpochMilli() * 1_000_000L;
            this.tick = System.nanoTime();
        }

        public void identity(String display, UUID uuid) {
            if (context == null) return;
            if (display != null && display.matches("(?:INC|INV|COD|PKG|REP|VAL|RUN)[0-9]{9,19}")) id = display;
            if (uuid != null) entity = uuid.toString();
        }

        public void outcome(String value) {
            if (context != null) outcome = switch (value) {
                case "error", "retry", "rejected", "failed", "abstained", "blocked", "empty" -> value;
                default -> "ok";
            };
        }

        @Override public void close() {
            if (context == null) return;
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
            long duration = Math.max(0, System.nanoTime() - tick);
            String ids = (id == null ? "" : ",\"operational_id\":\"" + id + "\"")
                    + (entity == null ? "" : ",\"entity_uuid\":\"" + entity + "\"");
            // Polls at an empty queue can dominate the buffer and have no correlated work.
            if (outcome.equals("empty")) return;
            String level = failed() ? "WARN" : "INFO";
            String log = "{\"timestamp\":\"" + Instant.now() + "\",\"severity\":\"" + level
                    + "\",\"service\":\"" + SERVICE + "\",\"environment\":\"" + ENVIRONMENT
                    + "\",\"trace_id\":\"" + context.trace() + "\",\"span_id\":\"" + context.span()
                    + "\",\"event\":\"" + name + "\",\"outcome\":\"" + outcome + "\",\"duration_ms\":"
                    + duration / 1_000_000 + ids + "}";
            String attrs = attr("repair.outcome", outcome) + (id == null ? "" : "," + attr("repair.operational_id", id))
                    + (entity == null ? "" : "," + attr("repair.entity_uuid", entity));
            String span = "{\"traceId\":\"" + context.trace() + "\",\"spanId\":\"" + context.span()
                    + "\",\"name\":\"" + name + "\",\"kind\":" + spanKind(name) + ",\"startTimeUnixNano\":\"" + started
                    + "\",\"endTimeUnixNano\":\"" + (started + duration) + "\",\"status\":{\"code\":" + (failed() ? 2 : 1)
                    + "},\"attributes\":[" + attrs + "]"
                    + (parent == null ? "" : ",\"parentSpanId\":\"" + parent.span() + "\"")
                    + (link == null ? "" : ",\"links\":[{\"traceId\":\"" + link.trace() + "\",\"spanId\":\"" + link.span() + "\"}]") + "}";
            EXPORT.offer(new Event(span, log));
        }

        private boolean failed() { return !outcome.equals("ok"); }
    }

    private static int spanKind(String name) {
        if (name.startsWith("http.")) return 2;
        if (name.startsWith("kafka.") && name.endsWith(".publish")) return 4;
        if (name.startsWith("kafka.") && name.endsWith(".consume")) return 5;
        return 1;
    }

    private static String attr(String key, String value) {
        return "{\"key\":\"" + key + "\",\"value\":{\"stringValue\":\"" + value + "\"}}";
    }

    private static String setting(String name, String fallback) {
        String value = System.getenv(name);
        return value != null && value.matches("[a-z][a-z0-9-]{0,31}") ? value : fallback;
    }

    private static void writeLogs(java.util.List<Event> batch) {
        String dir = System.getenv("C19_LOG_DIR");
        if (dir == null) return;
        var file = java.nio.file.Path.of(dir, SERVICE + ".jsonl");
        try {
            if (java.nio.file.Files.exists(file) && java.nio.file.Files.size(file) >= 2 * 1024 * 1024) {
                java.nio.file.Files.move(file, file.resolveSibling(SERVICE + ".jsonl.1"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            java.nio.file.Files.write(file, batch.stream().map(Event::log).toList(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException | RuntimeException ignored) {
            // Local logs are observational only.
        }
    }

    private static void export() {
        try (var http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).connectTimeout(Duration.ofSeconds(1)).build()) {
            var batch = new java.util.ArrayList<Event>(32);
            while (!Thread.currentThread().isInterrupted()) {
                batch.add(EXPORT.take());
                EXPORT.drainTo(batch, 31);
                String body = "{\"resourceSpans\":[{\"resource\":{\"attributes\":["
                        + attr("service.name", SERVICE) + "," + attr("deployment.environment.name", ENVIRONMENT) + "]},"
                        + "\"scopeSpans\":[{\"scope\":{\"name\":\"bank-repair\"},\"spans\":[" + String.join(",", batch.stream().map(Event::span).toList()) + "]}]}]}";
                writeLogs(batch);
                batch.clear();
                try {
                    var request = HttpRequest.newBuilder(URI.create(ENDPOINT + "/v1/traces")).timeout(Duration.ofSeconds(1))
                            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
                    http.send(request, HttpResponse.BodyHandlers.discarding());
                } catch (java.io.IOException | RuntimeException ignored) {
                    // Best effort. Do not retry or log collector failures on the application path.
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
