package local.bankscriptrepair.ngwi.supervision;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public final class ExecutionIdentityClient {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_REPLY_BYTES = 512;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ExecutionIdentityClient.class);
    private final URI endpoint;
    private final String token;
    private final HttpClient client;

    ExecutionIdentityClient(@Value("${ngwi.runtime.evidence.storage.endpoint:}") String endpoint,
                            @Value("${ngwi.runtime.evidence.storage.token:}") String token) {
        this.endpoint = endpoint.isBlank() ? null : URI.create(endpoint);
        this.token = token;
        if (this.endpoint != null && (!"127.0.0.1".equals(this.endpoint.getHost())
                || !"http".equals(this.endpoint.getScheme()) && !"https".equals(this.endpoint.getScheme())
                || this.endpoint.getPort() < 1 || this.endpoint.getRawUserInfo() != null
                || this.endpoint.getRawQuery() != null || this.endpoint.getRawFragment() != null
                || !"/internal/v1/snapshots".equals(this.endpoint.getPath())
                || !token.matches("[A-Za-z0-9_-]{32,256}")))
            throw new IllegalArgumentException("Invalid execution identifier storage configuration");
        client = this.endpoint == null ? null : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
                .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public Optional<String> register(UUID run) {
        if (endpoint == null) return Optional.empty();
        var request = HttpRequest.newBuilder(URI.create(endpoint + "/runs/" + run + "/identity"))
                .timeout(REQUEST_TIMEOUT).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var pending = client.sendAsync(request, info -> info.statusCode() == 200
                ? new SnapshotStorageClient.BoundedReply(MAX_REPLY_BYTES)
                : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var response = pending.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 200) {
                var value = JSON.readTree(response.body());
                String id = value.path("operationalId").asText();
                if (value.path("runId").asText().equals(run.toString()) && id.matches("RUN[0-9]{9,19}"))
                    return Optional.of(id);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
            // Evidence ingestion can register the same run independently.
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
        LOG.warn("component=execution-identity operation=register runId={} result=unavailable", run);
        return Optional.empty();
    }
}
