package local.bankscriptrepair.ngwi.supervision;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisStringCommands.SetOption;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;

/** Stores success reservations and cooldowns. Redis receives no snapshot or banking data. */
public final class RedisSnapshotSampler implements SnapshotSampler, AutoCloseable {
    private static final byte[] DELIVER = utf8("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], 'delivered', 'PX', ARGV[2])
            return 1
            """);
    private static final byte[] RELEASE = utf8("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('DEL', KEYS[1])
            """);

    private final LettuceConnectionFactory factory;
    private final StringRedisTemplate redis;
    private final String keyPrefix;
    private final byte[] intervalMillis;
    private final Duration commandTimeout;
    // Bound blocking Spring Data work even during lazy connection setup or a stalled handshake.
    private final ThreadPoolExecutor commands = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("ngwi-redis-sampling-", 0).factory());

    public record Settings(String host, Integer port, String namespace, Duration connectTimeout, Duration commandTimeout) {
        public Settings {
            host = host == null ? "127.0.0.1" : host;
            port = port == null ? 6380 : port;
            namespace = namespace == null ? "local" : namespace;
            connectTimeout = connectTimeout == null ? Duration.ofMillis(100) : connectTimeout;
            commandTimeout = commandTimeout == null ? Duration.ofMillis(75) : commandTimeout;
            if (host.isBlank() || port < 1 || port > 65535 || !namespace.matches("[a-zA-Z0-9_-]{1,48}")
                    || !validTimeout(connectTimeout, Duration.ofSeconds(1))
                    || !validTimeout(commandTimeout, Duration.ofMillis(150))) {
                throw new IllegalArgumentException("Invalid Redis sampling settings");
            }
        }
    }

    public RedisSnapshotSampler(Settings settings, Duration interval) {
        if (!validTimeout(interval, Duration.ofDays(30))) {
            throw new IllegalArgumentException("Invalid success sampling interval");
        }
        commandTimeout = settings.commandTimeout();
        keyPrefix = "ngwi:snapshot-sampling:v1:" + settings.namespace() + ":";
        intervalMillis = utf8(Long.toString(Math.ceilDiv(interval.toNanos(), 1_000_000)));
        var options = ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(settings.connectTimeout()).build())
                .timeoutOptions(TimeoutOptions.enabled(commandTimeout))
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .replayFilter(command -> true)
                .requestQueueSize(16)
                .build();
        var client = LettuceClientConfiguration.builder().clientOptions(options)
                .commandTimeout(commandTimeout).shutdownTimeout(commandTimeout).build();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(settings.host(), settings.port()), client);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @Override public Optional<Reservation> reserve(Key key, Budget budget) {
        byte[] redisKey = utf8(redisKey(key));
        byte[] token = utf8("pending:" + UUID.randomUUID());
        long lease;
        try {
            lease = budget.leaseMillis();
        } catch (TimeoutException expired) {
            return Optional.empty();
        }
        Boolean acquired = command(budget, connection -> connection.stringCommands()
                .set(redisKey, token, Expiration.milliseconds(lease), SetOption.SET_IF_ABSENT));
        if (!Boolean.TRUE.equals(acquired)) return Optional.empty();
        long leaseEnd = budget.leaseEnd();
        return Optional.of(new Reservation() {
            private final AtomicBoolean finished = new AtomicBoolean();

            @Override public void delivered() {
                finalizeReservation(budget, true);
            }

            @Override public void close() {
                finalizeReservation(budget, false);
            }

            @Override public void deliveredAfterStorage() {
                finalizeReservation(storageBudget(), true);
            }

            @Override public void releaseAfterStorage() {
                finalizeReservation(storageBudget(), false);
            }

            @Override public boolean expired() {
                return System.nanoTime() - leaseEnd >= 0;
            }

            private void finalizeReservation(Budget commandBudget, boolean delivered) {
                if (!finished.compareAndSet(false, true) || expired()) return;
                if (delivered) eval(commandBudget, DELIVER, redisKey, token, intervalMillis);
                else eval(commandBudget, RELEASE, redisKey, token);
            }
        });
    }

    private Budget storageBudget() {
        return new Budget(Deadline.after(commandTimeout), Duration.ZERO, Duration.ZERO);
    }

    private void eval(Budget budget, byte[] script, byte[]... keysAndArgs) {
        command(budget, (RedisCallback<Long>) connection ->
                connection.scriptingCommands().eval(script, ReturnType.INTEGER, 1, keysAndArgs));
    }

    private <T> T command(Budget budget, RedisCallback<T> operation) {
        if (Thread.currentThread().isInterrupted()) return null;
        long started = System.nanoTime();
        try {
            long wait = budget.waitNanos(commandTimeout);
            if (wait <= 0) return null;
            var cutoff = Deadline.from(started, Duration.ofNanos(wait));
            var task = commands.submit(() -> {
                if (cutoff.expired()) return null;
                return redis.execute((RedisCallback<T>) connection ->
                        cutoff.expired() || Thread.currentThread().isInterrupted() ? null : operation.doInRedis(connection));
            });
            try {
                T result = task.get(Math.max(0, wait - (System.nanoTime() - started)), TimeUnit.NANOSECONDS);
                return cutoff.expired() ? null : result;
            } finally {
                if (!task.isDone()) task.cancel(true);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException | ExecutionException | RejectedExecutionException error) {
            // An unanswered write may have executed. Only its TTL or a confirmed owner may change it.
            return null;
        } finally {
            budget.charge(System.nanoTime() - started);
        }
    }

    String redisKey(Key key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : new String[] {key.bankId(), key.scriptVersion(), key.artifactDigest(), key.operation().name()}) {
                byte[] bytes = utf8(part);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return keyPrefix + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean validTimeout(Duration value, Duration maximum) {
        return value.compareTo(Duration.ofMillis(1)) >= 0 && value.compareTo(maximum) <= 0;
    }

    @Override public void close() {
        commands.shutdownNow();
        factory.destroy();
    }
}
