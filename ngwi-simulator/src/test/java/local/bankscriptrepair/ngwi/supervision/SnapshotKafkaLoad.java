package local.bankscriptrepair.ngwi.supervision;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.utils.Utils;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

/** Synthetic Gate 4 harness. This entry point is excluded from the application artifact. */
public final class SnapshotKafkaLoad {
    private static final int BANKS = 15_000;
    private static final String DIGEST = "a".repeat(64);
    private static final BankOperation[] OPERATIONS = {
        BankOperation.LOGIN, BankOperation.GET_ACCOUNTS, BankOperation.GET_TRANSACTIONS
    };

    private SnapshotKafkaLoad() {}

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "lag" -> lag(args[1], args[2], Integer.parseInt(args[3]));
            case "drive" -> drive(args);
            default -> throw new IllegalArgumentException("Expected drive or lag");
        }
    }

    private static void drive(String[] args) throws Exception {
        String broker = args[1];
        int redisPort = Integer.parseInt(args[2]);
        String phase = args[3];
        double rate = Double.parseDouble(args[4]);
        int seconds = Integer.parseInt(args[5]);
        int partitions = Integer.parseInt(args[6]);
        boolean skew = Boolean.parseBoolean(args[7]);
        var spool = new SnapshotKafkaDelivery.SpoolSettings(Path.of(args[8]), null, null, null);
        int drainSeconds = Integer.parseInt(args[9]);
        var security = new java.util.HashMap<String, String>();
        if (args.length > 10) {
            var properties = new Properties();
            try (InputStream input = Files.newInputStream(Path.of(args[10]))) {
                properties.load(input);
            }
            properties.forEach((key, value) -> security.put((String) key, (String) value));
        }

        var settings = new SnapshotKafkaDelivery.Settings(broker, "load-" + phase, 64, 2,
                Duration.ofSeconds(2), security, spool);
        var redisSettings = new RedisSnapshotSampler.Settings("127.0.0.1", redisPort, "load-" + phase,
                Duration.ofMillis(100), Duration.ofMillis(150));
        var hot = new ArrayList<Integer>();
        var cold = new ArrayList<Integer>();
        for (int i = 0; i < BANKS; i++) {
            if (partition(i, partitions) == 0) hot.add(i);
            else cold.add(i);
        }
        int[] successes = new int[BANKS];
        int[] traffic = new int[partitions];
        int suppressed = 0;
        int offered = 0;
        long bytes = 0;
        int successfulIndex = 0;
        int failedIndex = 0;
        try (var sampler = new RedisSnapshotSampler(redisSettings, Duration.ofHours(1), true);
             var delivery = new SnapshotKafkaDelivery(settings, sampler)) {
            long start = System.nanoTime();
            for (int index = 0; index < Math.round(seconds * rate); index++) {
                long target = start + Math.round(index * 1_000_000_000d / rate);
                while (System.nanoTime() - target < 0) LockSupport.parkNanos(target - System.nanoTime());
                boolean failure = index % 7 < 2;
                int ordinal = failure ? failedIndex++ : successfulIndex++;
                int bank = skew ? skewed(index, hot, cold) : ordinal * 7919 % BANKS;
                int previousSuccesses = successes[bank];
                var operation = OPERATIONS[previousSuccesses % OPERATIONS.length];
                Map<BankOperation, SnapshotSampler.Reservation> reservations = Map.of();
                if (!failure) {
                    var key = new SnapshotSampler.Key(bank(bank), "v1", DIGEST, operation);
                    var budget = new SnapshotSampler.Budget(Deadline.after(Duration.ofMinutes(15)),
                            Duration.ZERO, Duration.ZERO);
                    var reservation = sampler.reserve(key, budget);
                    if (reservation.isEmpty()) {
                        suppressed++;
                        continue;
                    }
                    successes[bank]++;
                    reservations = Map.of(operation, reservation.get());
                }
                var capture = evidence(bank(bank), phase, operation, failure);
                var submission = SnapshotSubmission.from(capture, 0);
                var observed = new SnapshotKafkaEvents.Observed(1,
                        SnapshotKafkaEvents.id("observed", submission.run().runId(), 0), submission);
                bytes += SnapshotReceipts.JSON.writeValueAsBytes(observed).length;
                offered++;
                traffic[partition(bank, partitions)]++;
                var transferred = delivery.dispatch(List.of(capture), reservations);
                reservations.forEach((op, reservation) -> {
                    if (!transferred.contains(op)) reservation.close();
                });
            }
            Thread.sleep(Duration.ofSeconds(drainSeconds));
            int hottest = java.util.Arrays.stream(traffic).max().orElse(0);
            System.out.printf("LOAD_RESULT phase=%s offered=%d suppressed=%d bytes=%d hottest=%d dropped=%d uncertain=%d%n",
                    phase, offered, suppressed, bytes, hottest, delivery.droppedSnapshots(), delivery.unconfirmedSnapshots());
        }
    }

    private static int skewed(int index, List<Integer> hot, List<Integer> cold) {
        int block = index / 5;
        return index % 5 == 4 ? cold.get(block % cold.size())
                : hot.get((block * 4 + index % 5) % hot.size());
    }

    private static String bank(int index) {
        return "load-bank-" + index;
    }

    private static int partition(int index, int partitions) {
        return Utils.toPositive(Utils.murmur2(bank(index).getBytes(StandardCharsets.UTF_8))) % partitions;
    }

    private static HtmlSnapshotCollector.Capture evidence(String bank, String phase, BankOperation operation,
                                                           boolean failure) throws Exception {
        var run = new HtmlSnapshot.RunIdentity(UUID.randomUUID(), bank, "v1", phase, DIGEST);
        String alias = "ngwi-alias-" + run.runId().toString().replace("-", "");
        String row = "\n1\tdiv\t\t" + alias + "\t";
        String projection = "0\tbody\t\t\t" + row.repeat(565);
        String html = "<body>" + ("<div class=\"" + alias + "\"></div>").repeat(565) + "</body>";
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("ngwi-html-structure-v1\n" + html).getBytes(StandardCharsets.UTF_8)));
        var role = switch (operation) {
            case LOGIN -> PageRole.LOGIN_FORM;
            case GET_ACCOUNTS -> PageRole.ACCOUNTS;
            case GET_TRANSACTIONS -> PageRole.TRANSACTIONS;
            default -> throw new IllegalArgumentException("Unexpected load operation");
        };
        return new HtmlSnapshotCollector.Capture(new HtmlSnapshot(run, Instant.now(), operation,
                role, failure ? Outcome.FAILURE : Outcome.SUCCESS, html, hash), projection);
    }

    private static void lag(String broker, String group, int partitions) throws Exception {
        var targets = new java.util.HashMap<TopicPartition, OffsetSpec>();
        for (int i = 0; i < partitions; i++) {
            targets.put(new TopicPartition(SnapshotKafkaEvents.OBSERVED, i), OffsetSpec.latest());
        }
        try (var admin = Admin.create(Map.of("bootstrap.servers", broker, "default.api.timeout.ms", 2000, "request.timeout.ms", 1200))) {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    var ends = admin.listOffsets(targets).all().get(2, TimeUnit.SECONDS);
                    var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                            .get(2, TimeUnit.SECONDS);
                    long latest = 0;
                    long lag = 0;
                    long max = 0;
                    for (var entry : ends.entrySet()) {
                        var commit = offsets.get(entry.getKey());
                        long behind = Math.max(0, entry.getValue().offset() - (commit == null ? 0 : commit.offset()));
                        latest += entry.getValue().offset();
                        lag += behind;
                        max = Math.max(behind, max);
                    }
                    System.out.printf("%d,%d,%d,%d%n", System.currentTimeMillis(), latest, lag, max);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
                    System.out.printf("%d,unavailable%n", System.currentTimeMillis());
                }
                Thread.sleep(Duration.ofSeconds(2));
            }
        }
    }
}
