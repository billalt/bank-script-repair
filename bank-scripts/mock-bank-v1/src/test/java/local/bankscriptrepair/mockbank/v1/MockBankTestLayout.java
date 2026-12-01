package local.bankscriptrepair.mockbank.v1;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class MockBankTestLayout {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private MockBankTestLayout() {
    }

    static void set(URI bank, String version) throws IOException, InterruptedException {
        String body = "{\"version\":\"" + version + "\"}";
        var request = HttpRequest.newBuilder(bank.resolve("/admin/layout"))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals(body, response.body());
        }
    }
}
