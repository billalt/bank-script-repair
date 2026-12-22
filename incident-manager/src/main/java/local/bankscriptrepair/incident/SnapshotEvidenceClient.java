package local.bankscriptrepair.incident;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.io.ByteArrayOutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.DomSanitizer;
import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.DomNormalizationPolicies;
import tools.jackson.core.JacksonException;

@Component
@ConditionalOnProperty(name = "incident.diagnosis.enabled", havingValue = "true")
final class SnapshotEvidenceClient implements AutoCloseable {
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(4);
    private static final int MAX_METADATA = 8192;
    private static final byte[] STRUCTURAL_DOMAIN = "ngwi-html-structure-v1\n".getBytes(StandardCharsets.US_ASCII);
    private final URI base;
    private final String token;
    private final HttpClient http;
    private final DomNormalizationPolicies normalizationPolicies;

    SnapshotEvidenceClient(@Value("${incident.diagnosis.snapshot-url}") URI base,
                           @Value("${incident.diagnosis.read-token}") String token,
                           @Value("${dom.normalization.policy-file:}") String policyFile) {
        if (!"127.0.0.1".equals(base.getHost()) || !("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                || base.getPort() < 1 || base.getPort() > 65535 || base.getRawUserInfo() != null
                || base.getRawQuery() != null || base.getRawFragment() != null
                || !"/internal/v1/snapshots".equals(base.getRawPath())
                || token == null || !token.matches("[A-Za-z0-9_-]{32,256}")) {
            throw new IllegalArgumentException("Invalid loopback Snapshot Service diagnosis configuration");
        }
        this.base = base;
        this.token = token;
        this.normalizationPolicies = DomNormalizationPolicies.load(policyFile);
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
                .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    Optional<EvidenceReference> baseline(EvidenceReference failure) throws InterruptedException {
        var run = failure.run();
        String query = "/baseline?bankId=" + run.bankId() + "&scriptVersion=" + run.scriptVersion()
                + "&artifactDigest=" + run.artifactDigest() + "&operation=" + failure.operation().name()
                + "&pageRole=" + failure.pageRole().name() + "&before=" + failure.observedAt();
        var response = request(query, MAX_METADATA);
        if (response.isEmpty()) return Optional.empty();
        var selected = metadata(response.get());
        if (!selected.baselineFor(failure)) throw new EvidenceFailure(Fault.CORRUPT);
        return Optional.of(selected);
    }

    DomNormalization.Result verify(EvidenceReference pinned) throws InterruptedException {
        return normalizationPolicies.normalize(new String(verifiedHtml(pinned), StandardCharsets.US_ASCII),
                pinned.run(), pinned.pageRole());
    }

    byte[] verifiedHtml(EvidenceReference pinned) throws InterruptedException {
        return verifiedSnapshot(pinned).html();
    }

    record VerifiedSnapshot(byte[] html, boolean verifiedSelectorPolicy) {}

    VerifiedSnapshot verifiedSnapshot(EvidenceReference pinned) throws InterruptedException {
        String path = "/" + pinned.run().runId() + "/" + pinned.observationNo();
        var actual = metadata(request(path, MAX_METADATA).orElseThrow(() -> new EvidenceFailure(Fault.MISSING)));
        if (!actual.equals(pinned)) throw new EvidenceFailure(Fault.CORRUPT);
        var response = requestResponse(path + "/html", pinned.byteLength())
                .orElseThrow(() -> new EvidenceFailure(Fault.MISSING));
        byte[] html = response.body();
        if (html.length != pinned.byteLength() || !FailureEvent.digest(html).equals(pinned.contentSha256())) {
            throw new EvidenceFailure(Fault.CORRUPT);
        }
        byte[] domain = new byte[STRUCTURAL_DOMAIN.length + html.length];
        System.arraycopy(STRUCTURAL_DOMAIN, 0, domain, 0, STRUCTURAL_DOMAIN.length);
        for (int i = 0; i < html.length; i++) {
            if (html[i] < 32 || html[i] > 126) throw new EvidenceFailure(Fault.CORRUPT);
            domain[STRUCTURAL_DOMAIN.length + i] = html[i];
        }
        if (!FailureEvent.digest(domain).equals(pinned.structuralSha256())) throw new EvidenceFailure(Fault.CORRUPT);
        boolean verifiedPolicy = response.headers().allValues(DomSanitizer.SELECTOR_POLICY_HEADER)
                .equals(List.of(DomSanitizer.SELECTOR_POLICY_V1));
        return new VerifiedSnapshot(html, verifiedPolicy);
    }

    record ManifestView(RunEvidence manifest, Map<Integer, String> availability) {}
    private record ObservationStatus(RunEvidence.Observation observation, String availability, String contentSha256) {}

    Optional<ManifestView> runEvidence(HtmlSnapshot.RunIdentity run) throws InterruptedException {
        var response = request("/runs/" + run.runId() + "/evidence", 96 * 1024);
        if (response.isEmpty()) return Optional.empty();
        try {
            var tree = FailureEvent.JSON.readTree(response.orElseThrow());
            var manifest = FailureEvent.JSON.treeToValue(tree.path("manifest"), RunEvidence.class);
            var refs = tree.path("references");
            if (manifest == null || !run.equals(manifest.run()) || !refs.isArray()
                    || refs.size() != manifest.observations().size()) throw new EvidenceFailure(Fault.CORRUPT);
            var availability = new HashMap<Integer, String>();
            for (var value : refs) {
                var ref = FailureEvent.JSON.treeToValue(value, ObservationStatus.class);
                if (ref == null || !manifest.observations().contains(ref.observation())
                        || !List.of("METADATA_MATCHED", "UNAVAILABLE", "IDENTITY_MISMATCH").contains(ref.availability())
                        || ("METADATA_MATCHED".equals(ref.availability()) != FailureEvent.hash(ref.contentSha256()))
                        || availability.putIfAbsent(ref.observation().observationNo(), ref.availability()) != null)
                    throw new EvidenceFailure(Fault.CORRUPT);
            }
            return Optional.of(new ManifestView(manifest, Map.copyOf(availability)));
        } catch (JacksonException | IllegalArgumentException | NullPointerException error) {
            throw new EvidenceFailure(Fault.CORRUPT);
        }
    }

    Optional<EvidenceReference> observation(HtmlSnapshot.RunIdentity run, int number) throws InterruptedException {
        var metadata = request("/" + run.runId() + "/" + number, MAX_METADATA).map(SnapshotEvidenceClient::metadata);
        if (metadata.isPresent() && (!run.equals(metadata.get().run()) || metadata.get().observationNo() != number))
            throw new EvidenceFailure(Fault.CORRUPT);
        return metadata;
    }

    String profileId(EvidenceReference pinned) {
        return normalizationPolicies.profileId(pinned.run(), pinned.pageRole());
    }

    Map<UUID, String> executionIds(List<UUID> runs) {
        var identifiers = new java.util.HashMap<UUID, String>();
        try {
            for (int start = 0; start < runs.size(); start += 100) {
                var batch = runs.subList(start, Math.min(start + 100, runs.size()));
                String query = String.join("&", batch.stream().map(id -> "runId=" + id).toList());
                var bytes = request("/execution-identities?" + query, 12_288);
                if (bytes.isEmpty()) return identifiers;
                var values = FailureEvent.JSON.readTree(bytes.get());
                for (var value : values) {
                    UUID id = UUID.fromString(value.path("runId").asText());
                    String display = value.path("operationalId").asText();
                    if (batch.contains(id) && display.matches("RUN[0-9]{9,19}")) identifiers.put(id, display);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException unavailable) {
            // Identifiers supplement reports. Evidence remains available by UUID.
        }
        return identifiers;
    }

    Optional<UUID> executionUuid(String display) {
        if (!display.matches("RUN[0-9]{9,19}")) return Optional.empty();
        try {
            return request("/runs/" + display + "/identity", 512)
                    .map(bytes -> FailureEvent.JSON.readTree(bytes))
                    .filter(value -> value.path("operationalId").asText().equals(display))
                    .map(value -> UUID.fromString(value.path("runId").asText()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private Optional<byte[]> request(String path, int limit) throws InterruptedException {
        return requestResponse(path, limit).map(HttpResponse::body);
    }

    private Optional<HttpResponse<byte[]>> requestResponse(String path, int limit) throws InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create(base.toASCIIString() + path)).timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token);
        String trace = RepairTelemetry.header();
        if (trace != null) builder.header("traceparent", trace);
        var request = builder.GET().build();
        var pending = http.sendAsync(request, info -> info.statusCode() == 200 ? new LimitedBody(limit)
                : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var response = pending.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return switch (response.statusCode()) {
                case 200 -> Optional.of(response);
                case 404 -> Optional.empty();
                case 422 -> throw new EvidenceFailure(Fault.CORRUPT);
                case 401, 403 -> throw new EvidenceFailure(Fault.ACCESS_DENIED);
                case 408, 429 -> throw new EvidenceFailure(Fault.UNAVAILABLE);
                default -> throw new EvidenceFailure(response.statusCode() >= 500 ? Fault.UNAVAILABLE : Fault.CORRUPT);
            };
        } catch (TimeoutException error) {
            pending.cancel(true);
            throw new EvidenceFailure(Fault.UNAVAILABLE);
        } catch (ExecutionException error) {
            for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof OversizedBody) throw new EvidenceFailure(Fault.CORRUPT);
            }
            throw new EvidenceFailure(Fault.UNAVAILABLE);
        } catch (InterruptedException error) {
            pending.cancel(true);
            throw error;
        }
    }

    static EvidenceReference metadata(byte[] bytes) {
        try {
            var wire = FailureEvent.JSON.readValue(FailureEvent.utf8(bytes), Metadata.class);
            var instant = Instant.parse(wire.observedAt());
            return new EvidenceReference(wire.run(), wire.observationNo(), instant.getEpochSecond(), instant.getNano(),
                    wire.operation(), wire.pageRole(), wire.outcome(), wire.structuralSha256(), wire.contentSha256(),
                    wire.byteLength());
        } catch (JacksonException | java.nio.charset.CharacterCodingException | DateTimeParseException
                 | IllegalArgumentException | NullPointerException error) {
            throw new EvidenceFailure(Fault.CORRUPT);
        }
    }

    @Override public void close() {
        http.shutdownNow();
    }

    record Metadata(HtmlSnapshot.RunIdentity run, Integer observationNo, String observedAt, BankOperation operation,
                    PageRole pageRole, Outcome outcome, String structuralSha256, String contentSha256,
                    Integer byteLength) {}

    enum Fault { MISSING, CORRUPT, ACCESS_DENIED, UNAVAILABLE }

    static final class EvidenceFailure extends RuntimeException {
        final Fault fault;

        EvidenceFailure(Fault fault) {
            super(fault.name());
            this.fault = fault;
        }
    }

    private static final class OversizedBody extends RuntimeException {}

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBody(int limit) { this.limit = limit; }
        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new OversizedBody());
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
