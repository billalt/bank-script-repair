package local.bankscriptrepair.ngwi.api;

import local.bankscriptrepair.ngwi.supervision.RedisSnapshotSampler;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.context.support.TestPropertySourceUtils;

import static org.junit.jupiter.api.Assertions.*;

class RedisSamplingConfigurationTest {
    @Test void createsRedisSamplerOnlyWhenEvidenceAndRedisAreBothSelected() {
        try (var defaults = context();
             var disabled = context("ngwi.runtime.evidence.sampler=redis");
             var inMemory = context("ngwi.runtime.evidence.enabled=true");
             var redis = context("ngwi.runtime.evidence.enabled=true", "ngwi.runtime.evidence.sampler=redis",
                     "ngwi.runtime.evidence.redis.port=1")) {
            assertTrue(defaults.getBeansOfType(RedisSnapshotSampler.class).isEmpty());
            assertTrue(disabled.getBeansOfType(RedisSnapshotSampler.class).isEmpty());
            assertTrue(inMemory.getBeansOfType(RedisSnapshotSampler.class).isEmpty());
            assertNotNull(redis.getBean(RedisSnapshotSampler.class));
        }
    }

    private static AnnotationConfigApplicationContext context(String... properties) {
        var context = new AnnotationConfigApplicationContext();
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, properties);
        context.register(ApiConfiguration.class);
        context.refresh();
        return context;
    }
}
