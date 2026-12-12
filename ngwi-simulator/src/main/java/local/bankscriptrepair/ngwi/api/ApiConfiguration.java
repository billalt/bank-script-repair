package local.bankscriptrepair.ngwi.api;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;
import local.bankscriptrepair.ngwi.supervision.RedisSnapshotSampler;
import local.bankscriptrepair.ngwi.supervision.RunSupervisor;
import local.bankscriptrepair.ngwi.supervision.SnapshotStorageDelivery;
import local.bankscriptrepair.ngwi.supervision.SnapshotKafkaDelivery;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ApiConfiguration.Settings.class)
class ApiConfiguration {
    private final ApplicationContext context;
    private final ObjectProvider<RunSupervisor> supervisors;

    ApiConfiguration(ApplicationContext context, ObjectProvider<RunSupervisor> supervisors) {
        this.context = context;
        this.supervisors = supervisors;
    }

    @EventListener
    void closeSupervisor(ContextClosedEvent event) {
        // Start bounded worker cleanup before Spring waits for active HTTP requests.
        if (event.getApplicationContext() == context) {
            supervisors.ifAvailable(RunSupervisor::close);
        }
    }

    @Bean
    FilterRegistrationBean<LocalApiFilter> localApiFilter() {
        var registration = new FilterRegistrationBean<>(new LocalApiFilter());
        registration.addUrlPatterns("/api/v1/*");
        return registration;
    }

    @Bean
    @ConditionalOnProperty(prefix = "ngwi", name = {"catalog-path", "artifact-root"})
    BankScriptRegistry scriptRegistry(Settings settings) {
        return new BankScriptRegistry(settings.catalogPath(), settings.artifactRoot());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "ngwi", name = {"catalog-path", "artifact-root", "runtime.image-id"})
    RunSupervisor runSupervisor(BankScriptRegistry registry, Settings settings,
                                ObjectProvider<RedisSnapshotSampler> redisSampler,
                                ObjectProvider<SnapshotStorageDelivery> storage,
                                ObjectProvider<SnapshotKafkaDelivery> kafka) throws IOException {
        var runtime = settings.runtime();
        var evidence = runtime.evidence();
        if (evidence == null || !Boolean.TRUE.equals(evidence.enabled())) {
            return new RunSupervisor(registry, runtime.configuration());
        }
        var sampler = evidence.sampler() == Sampler.REDIS ? redisSampler.getObject() : null;
        if (evidence.delivery() == Delivery.STORAGE) {
            return RunSupervisor.withStorage(registry, runtime.configuration(), evidence.policy(),
                    evidence.interval(), sampler, storage.getObject());
        }
        if (evidence.delivery() == Delivery.KAFKA) {
            return RunSupervisor.withKafka(registry, runtime.configuration(), evidence.policy(), sampler, kafka.getObject());
        }
        if (sampler != null) {
            return RunSupervisor.withSampler(registry, runtime.configuration(), evidence.policy(), sampler);
        }
        return new RunSupervisor(registry, runtime.configuration(), evidence.policy(), evidence.interval());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "ngwi.runtime.evidence", name = "enabled", havingValue = "true")
    static class EvidenceBackendsConfiguration {
        @Bean(destroyMethod = "close")
        @ConditionalOnProperty(prefix = "ngwi.runtime.evidence", name = "sampler", havingValue = "redis")
        RedisSnapshotSampler redisSnapshotSampler(Settings settings) {
            var evidence = settings.runtime().evidence();
            var redis = evidence.redis() == null
                    ? new RedisSnapshotSampler.Settings(null, null, null, null, null) : evidence.redis();
            return new RedisSnapshotSampler(redis, evidence.interval(), evidence.delivery() == Delivery.KAFKA);
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnProperty(prefix = "ngwi.runtime.evidence", name = "delivery", havingValue = "kafka")
        SnapshotKafkaDelivery snapshotKafkaDelivery(Settings settings, ObjectProvider<RedisSnapshotSampler> redis,
                @Value("${failure.release-catalog:}") String releases,
                @Value("${ngwi.runtime.evidence.failure-classification:false}") boolean enabled,
                @Value("${ngwi.runtime.evidence.run-timeline:false}") boolean timeline,
                @Value("${ngwi.runtime.evidence.redis.warmup:false}") boolean warmup) {
            var evidence = settings.runtime().evidence();
            if (evidence.kafka() == null || evidence.sampler() != Sampler.REDIS) {
                throw new IllegalArgumentException("Kafka snapshot delivery requires Kafka settings and Redis sampling");
            }
            var sampler = redis.getObject();
            if (warmup && !sampler.warmup()) {
                throw new IllegalStateException("Redis evidence sampler did not become ready during bounded startup warm-up");
            }
            return new SnapshotKafkaDelivery(evidence.kafka(), sampler, evidence.policy().trustedSelectors(),
                    enabled ? ReleaseEvidence.load(releases) : null, timeline);
        }

        @Bean
        @ConditionalOnProperty(prefix = "ngwi.runtime.evidence", name = "delivery", havingValue = "kafka")
        MeterBinder snapshotKafkaMetrics(SnapshotKafkaDelivery delivery) {
            return registry -> {
                Gauge.builder("ngwi.snapshot.kafka.queue.depth", delivery, SnapshotKafkaDelivery::queuedSnapshots)
                        .description("Snapshots waiting in the Kafka delivery queue").register(registry);
                FunctionCounter.builder("ngwi.snapshot.kafka.dropped", delivery, SnapshotKafkaDelivery::droppedSnapshots)
                        .description("Snapshots dropped by Kafka intake or disk fallback").register(registry);
                FunctionCounter.builder("ngwi.run.evidence.kafka.dropped", delivery, SnapshotKafkaDelivery::droppedRunEvidence)
                        .description("Run evidence manifests discarded before confirmed delivery").register(registry);
                FunctionCounter.builder("ngwi.snapshot.kafka.unconfirmed", delivery,
                                SnapshotKafkaDelivery::unconfirmedSnapshots)
                        .description("Kafka send attempts without a confirmed acknowledgment").register(registry);
            };
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnProperty(prefix = "ngwi.runtime.evidence", name = "delivery", havingValue = "storage")
        SnapshotStorageDelivery snapshotStorageDelivery(Settings settings) {
            var evidence = settings.runtime().evidence();
            if (evidence.storage() == null) throw new IllegalArgumentException("Snapshot storage settings are required");
            return new SnapshotStorageDelivery(evidence.storage(), evidence.policy().trustedSelectors());
        }
    }

    @ConfigurationProperties("ngwi")
    record Settings(Path catalogPath, Path artifactRoot, RuntimeSettings runtime, Map<String, BankScriptConfig> banks) {
        Settings {
            banks = banks == null ? Map.of() : Map.copyOf(banks);
        }
    }

    record RuntimeSettings(Path dockerExecutable, Path dockerSocket, Path seccompProfile, String network,
                           String imageId, Path journalDirectory, Integer capacity, Duration executionTimeout,
                           Duration cleanupTimeout, RunSupervisor.ResourceLimits resources, EvidenceSettings evidence) {
        RunSupervisor.Configuration configuration() {
            return new RunSupervisor.Configuration(dockerExecutable, dockerSocket, seccompProfile, network, imageId,
                    journalDirectory, capacity == null ? RunSupervisor.DEFAULT_CAPACITY : capacity,
                    executionTimeout == null ? Duration.ofSeconds(45) : executionTimeout,
                    cleanupTimeout == null ? Duration.ofSeconds(8) : cleanupTimeout,
                    resources == null ? RunSupervisor.ResourceLimits.DEFAULT : resources);
        }
    }

    enum Sampler { IN_MEMORY, REDIS }
    enum Delivery { IN_MEMORY, STORAGE, KAFKA }

    record EvidenceSettings(Boolean enabled, Duration successInterval, String aliasKey, Set<String> trustedSelectors,
                            Duration captureTimeout, Sampler sampler, RedisSnapshotSampler.Settings redis,
                            Delivery delivery, SnapshotStorageDelivery.Settings storage, SnapshotKafkaDelivery.Settings kafka) {
        Duration interval() {
            return successInterval == null ? Duration.ofHours(1) : successInterval;
        }

        Policy policy() {
            if (aliasKey == null || !aliasKey.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("Snapshot evidence requires a 32-byte hex key");
            }
            var defaults = Policy.defaults(trustedSelectors == null ? Set.of() : trustedSelectors,
                    HexFormat.of().parseHex(aliasKey));
            return captureTimeout == null ? defaults : new Policy(captureTimeout, defaults.headroom(),
                    defaults.maxNodes(), defaults.maxDepth(), defaults.maxSnapshotBytes(), defaults.maxRunBytes(),
                    defaults.trustedSelectors(), defaults.aliasKey());
        }

        @Override public String toString() {
            return "EvidenceSettings[enabled=" + enabled + "]";
        }
    }
}
