package local.bankscriptrepair.ngwi.supervision;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

final class SnapshotStorageClient implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final int MAX_REPLY_BYTES = 8 * 1024;
    private final SnapshotStorageDelivery.Settings settings;
    private final HttpClient client;

    SnapshotStorageClient(SnapshotStorageDelivery.Settings settings) {
        this.settings = settings;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(ProxySelector.of(null))
                .version(HttpClient.Version.HTTP_1_1).build();
    }

    Result send(HtmlSnapshot snapshot, int observationNo, byte[] payload) {
        var request = HttpRequest.newBuilder(settings.endpoint()).timeout(settings.requestTimeout())
                .header("Authorization", "Bearer " + settings.token()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
        var response = client.sendAsync(request, ignored -> new BoundedReply(MAX_REPLY_BYTES));
        try {
            var reply = response.get(settings.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
            int status = reply.statusCode();
            if (status == 200) {
                var receipt = JSON.readValue(reply.body(), Receipt.class);
                byte[] html = snapshot.sanitizedHtml().getBytes(StandardCharsets.UTF_8);
                var expected = new Receipt(snapshot.run(), observationNo, snapshot.observedAt(), snapshot.operation(),
                        snapshot.pageRole(), snapshot.outcome(), snapshot.structuralSha256(), sha256(html), html.length);
                return expected.equals(receipt) ? Result.ACKNOWLEDGED : Result.RETRY;
            }
            return status == 408 || status == 425 || status == 429 || status >= 500 ? Result.RETRY : Result.REJECTED;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.RETRY;
        } catch (ExecutionException | TimeoutException | RuntimeException error) {
            return Result.RETRY;
        } finally {
            if (!response.isDone()) response.cancel(true);
        }
    }

    @Override public void close() {
        client.shutdownNow();
    }

    enum Result { ACKNOWLEDGED, RETRY, REJECTED }

    private record Receipt(HtmlSnapshot.RunIdentity run, Integer observationNo, Instant observedAt, BankOperation operation,
                           PageRole pageRole, Outcome outcome, String structuralSha256, String contentSha256,
                           Integer byteLength) {}

    private static String sha256(byte[] html) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(html));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    static final class BoundedReply implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        BoundedReply(int limit) { this.limit = limit; }

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Storage receipt exceeds its limit"));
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
