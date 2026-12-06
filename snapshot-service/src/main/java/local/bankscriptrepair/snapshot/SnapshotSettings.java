package local.bankscriptrepair.snapshot;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("snapshot")
record SnapshotSettings(String apiToken, String evidenceReadToken, Set<String> trustedSelectors, Duration orphanGrace, S3 s3) {
    SnapshotSettings {
        if (apiToken == null || !apiToken.matches("[A-Za-z0-9_-]{32,256}")) {
            throw new IllegalArgumentException("A private snapshot API token is required");
        }
        evidenceReadToken = evidenceReadToken == null || evidenceReadToken.isEmpty() ? null : evidenceReadToken;
        if (evidenceReadToken != null && (!evidenceReadToken.matches("[A-Za-z0-9_-]{32,256}")
                || evidenceReadToken.equals(apiToken))) {
            throw new IllegalArgumentException("Snapshot evidence requires a distinct read token");
        }
        trustedSelectors = trustedSelectors == null ? Set.of() : Set.copyOf(trustedSelectors);
        if (trustedSelectors.size() > 512 || trustedSelectors.stream().anyMatch(
                token -> !token.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}") || token.startsWith("ngwi-alias-"))) {
            throw new IllegalArgumentException("Invalid trusted snapshot selectors");
        }
        orphanGrace = orphanGrace == null ? Duration.ofHours(1) : orphanGrace;
        if (orphanGrace.isNegative() || orphanGrace.compareTo(Duration.ofDays(30)) > 0 || s3 == null) {
            throw new IllegalArgumentException("Invalid snapshot storage configuration");
        }
    }

    record S3(URI endpoint, String bucket, String accessKey, String secretKey) {
        S3 {
            if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                    || endpoint.getQuery() != null || endpoint.getFragment() != null
                    || (!endpoint.getPath().isEmpty() && !endpoint.getPath().equals("/"))
                    || !("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                    || bucket == null || !bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
                    || accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
                throw new IllegalArgumentException("Invalid snapshot object store configuration");
            }
        }

        @Override public String toString() { return "S3[bucket=" + bucket + "]"; }
    }

    @Override public String toString() { return "SnapshotSettings"; }
}
