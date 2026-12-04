package local.bankscriptrepair.snapshot;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Component
final class SnapshotObjects {
    private static final String PREFIX = "html/v1/sha256/";
    private static final Pattern KEY = Pattern.compile(PREFIX + "[a-f0-9]{2}/([a-f0-9]{64})\\.html");
    private final S3Client client;
    private final String bucket;

    SnapshotObjects(S3Client client, SnapshotSettings settings) {
        this.client = client;
        bucket = settings.s3().bucket();
    }

    static S3Client client(SnapshotSettings.S3 settings) {
        return S3Client.builder().endpointOverride(settings.endpoint()).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(settings.accessKey(), settings.secretKey())))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(1))
                        .socketTimeout(Duration.ofSeconds(2)))
                .overrideConfiguration(config -> config.apiCallAttemptTimeout(Duration.ofSeconds(3))
                        .apiCallTimeout(Duration.ofSeconds(4))
                        .retryStrategy(retries -> retries.maxAttempts(1)))
                .build();
    }

    void putVerified(SnapshotObservation observation, byte[] html) {
        String hash = observation.contentSha256();
        try {
            client.putObject(request -> request.bucket(bucket).key(key(hash)).ifNoneMatch("*")
                    .contentType("text/html; charset=UTF-8")
                    .checksumSHA256(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(hash))),
                    RequestBody.fromBytes(html));
        } catch (S3Exception error) {
            // A conditional loser must still verify the existing object before publishing metadata.
            if (error.statusCode() != 412) throw error;
        }
        readVerified(observation);
    }

    byte[] readVerified(SnapshotObservation observation) {
        int length = observation.byteLength();
        var request = GetObjectRequest.builder().bucket(bucket).key(key(observation.contentSha256())).build();
        return client.getObject(request, (response, stream) -> {
            if (length < 1 || length > HtmlSnapshotCollector.MAX_STORED_HTML_BYTES
                    || response.contentLength() == null || response.contentLength() != length) {
                stream.abort();
                throw SnapshotFailure.unavailable();
            }
            byte[] html = stream.readNBytes(length + 1);
            if (html.length != length || !sha256(html).equals(observation.contentSha256())) {
                throw SnapshotFailure.unavailable();
            }
            return html;
        });
    }

    Page list(int limit, String cursor) {
        var response = client.listObjectsV2(request -> request.bucket(bucket).prefix(PREFIX)
                .maxKeys(limit).continuationToken(cursor));
        var objects = response.contents().stream().flatMap(object -> {
            var matcher = KEY.matcher(object.key());
            if (!matcher.matches() || !key(matcher.group(1)).equals(object.key())) {
                return Stream.empty();
            }
            return Stream.of(new StoredObject(object.key(), matcher.group(1), object.lastModified()));
        }).toList();
        return new Page(objects, response.nextContinuationToken());
    }

    static String key(String hash) {
        return PREFIX + hash.substring(0, 2) + "/" + hash + ".html";
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    record StoredObject(String key, String contentSha256, Instant lastModified) {}
    record Page(List<StoredObject> objects, String nextCursor) {}
}
