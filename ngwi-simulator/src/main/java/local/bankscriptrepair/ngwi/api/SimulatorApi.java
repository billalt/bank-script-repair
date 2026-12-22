package local.bankscriptrepair.ngwi.api;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.NoSuchElementException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import local.bankscriptrepair.ngwi.supervision.ExecutionIdentityClient;
import local.bankscriptrepair.ngwi.execution.ExecutionJson;
import local.bankscriptrepair.ngwi.execution.RunRequest;
import local.bankscriptrepair.ngwi.execution.RunStatus;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;
import local.bankscriptrepair.ngwi.supervision.RunSupervisor;

@RestController
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
final class SimulatorApi {
    private static final int MAX_REQUEST_BYTES = 4096;
    private final ObjectProvider<BankScriptRegistry> registries;
    private final ObjectProvider<RunSupervisor> supervisors;
    private final ApiConfiguration.Settings settings;
    private final ExecutionIdentityClient identities;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SimulatorApi.class);

    SimulatorApi(ObjectProvider<BankScriptRegistry> registries, ObjectProvider<RunSupervisor> supervisors,
                 ApiConfiguration.Settings settings, ExecutionIdentityClient identities) {
        this.registries = registries;
        this.supervisors = supervisors;
        this.settings = settings;
        this.identities = identities;
    }

    @GetMapping("/scripts")
    ResponseEntity<?> scripts() {
        var registry = registries.getIfAvailable();
        if (registry == null) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "CATALOG_UNAVAILABLE");
        }
        try {
            return ResponseEntity.ok(registry.list());
        } catch (IllegalArgumentException error) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "CATALOG_UNAVAILABLE");
        }
    }

    @PostMapping("/runs")
    ResponseEntity<?> run(HttpServletRequest http) {
        if (!isUtf8Json(http.getContentType())) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_RUN_REQUEST");
        }
        RunRequest request;
        try {
            request = decodeRequest(http);
        } catch (IOException | IllegalArgumentException error) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_RUN_REQUEST");
        }

        var supervisor = supervisors.getIfAvailable();
        if (supervisor == null) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "EXECUTION_UNAVAILABLE");
        }
        try {
            var admitted = supervisor.runUsing(request, script -> {
                var config = settings.banks().get(script.bankId());
                if (config == null) {
                    throw new UnconfiguredBank();
                }
                return config;
            });
            if (admitted.isEmpty()) {
                return error(HttpStatus.SERVICE_UNAVAILABLE, "CAPACITY_UNAVAILABLE");
            }
            var outcome = admitted.orElseThrow();
            var identity = identities.register(outcome.runId());
            if (identity.isPresent()) {
                try (var span = RepairTelemetry.linked("script.result", RepairTelemetry.anchor("run", outcome.runId()))) {
                    span.identity(identity.orElseThrow(), outcome.runId());
                    span.outcome(outcome.status().name().equals("SUCCESS") ? "ok" : "failed");
                }
                LOG.info("component=script-execution runId={} operationalId={} status={}",
                        outcome.runId(), identity.orElseThrow(), outcome.status());
                return ResponseEntity.status(statusFor(outcome.status())).body(
                        outcome.withOperationalId(identity.orElseThrow()));
            }
            return ResponseEntity.status(statusFor(outcome.status())).body(outcome);
        } catch (NoSuchElementException error) {
            return error(HttpStatus.NOT_FOUND, "SCRIPT_NOT_FOUND");
        } catch (UnconfiguredBank error) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "EXECUTION_UNAVAILABLE");
        } catch (IllegalArgumentException error) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "CATALOG_UNAVAILABLE");
        }
    }

    private static RunRequest decodeRequest(HttpServletRequest http) throws IOException {
        if (http.getQueryString() != null) {
            throw new IOException("Run requests do not take query parameters");
        }
        byte[] body = http.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            throw new IOException("Run request exceeds size limit");
        }
        var decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body));
        return ExecutionJson.decodeRequest(decoded.toString());
    }

    private static boolean isUtf8Json(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            var type = MediaType.parseMediaType(contentType);
            return MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)
                    && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static HttpStatus statusFor(RunStatus status) {
        return switch (status) {
            case SUCCESS, SCRIPT_FAILURE -> HttpStatus.OK;
            case INFRASTRUCTURE_FAILURE -> HttpStatus.BAD_GATEWAY;
            case TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
        };
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(new ApiError(code));
    }

    private record ApiError(String code) {}

    private static final class UnconfiguredBank extends RuntimeException {}
}
