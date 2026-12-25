package local.bankscriptrepair.bcr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BankConnectivityRuntimeApplicationTest {
    @Autowired
    private ApplicationContext context;

    @LocalServerPort
    private int port;

    @Test
    void startsApplication() {
        assertNotNull(context.getBean(BankConnectivityRuntimeApplication.class));
    }

    @Test
    void exposesOnlyHealthStatus() throws Exception {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var health = get(client, "/actuator/health");

            assertEquals(200, health.statusCode());
            assertEquals("{\"status\":\"UP\"}", health.body());
            for (String path : new String[] {"/actuator", "/actuator/env", "/actuator/configprops", "/actuator/info",
                    "/actuator/health/liveness", "/actuator/health/readiness"}) {
                assertEquals(404, get(client, path).statusCode(), path);
            }
        }
    }

    @Test
    void reportsApiUnavailableWithoutLocalConfiguration() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            var scripts = get(client, "/api/v1/scripts");
            assertEquals(503, scripts.statusCode());
            assertEquals("no-store", scripts.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals("{\"code\":\"CATALOG_UNAVAILABLE\"}", scripts.body());

            var run = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/runs"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"bankId\":\"mock-bank\"}"))
                    .timeout(Duration.ofSeconds(3)).build();
            var unavailable = client.send(run, HttpResponse.BodyHandlers.ofString());
            assertEquals(503, unavailable.statusCode());
            assertEquals("no-store", unavailable.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals("{\"code\":\"EXECUTION_UNAVAILABLE\"}", unavailable.body());
        }
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
