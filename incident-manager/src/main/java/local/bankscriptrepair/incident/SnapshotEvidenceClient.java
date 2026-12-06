package local.bankscriptrepair.incident;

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
import java.util.Optional;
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
        String path = "/" + pinned.run().runId() + "/" + pinned.observationNo();
        var actual = metadata(request(path, MAX_METADATA).orElseThrow(() -> new EvidenceFailure(Fault.MISSING)));
        if (!actual.equals(pinned)) throw new EvidenceFailure(Fault.CORRUPT);
        byte[] html = request(path + "/html", pinned.byteLength()).orElseThrow(() -> new EvidenceFailure(Fault.MISSING));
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
        return html;
    }

    String profileId(EvidenceReference pinned) {
        return normalizationPolicies.profileId(pinned.run(), pinned.pageRole());
    }

    private Optional<byte[]> request(String path, int limit) throws InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(base.toASCIIString() + path)).timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token).GET().build();
        var pending = http.sendAsync(request, info -> info.statusCode() == 200 ? new LimitedBody(limit)
                : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var response = pending.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return switch (response.statusCode()) {
                case 200 -> Optional.of(response.body());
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
