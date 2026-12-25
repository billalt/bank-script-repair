package local.bankscriptrepair.bcr;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LegacyRuntimePropertiesTest {
    @Test
    void aliasesKeepPropertySourcePrecedenceAndLeaveExplicitBcrValuesInControl() {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.addFirst(new MapPropertySource("defaults", Map.of("bcr.runtime.evidence.enabled", "false")));
        sources.addFirst(new SystemEnvironmentPropertySource("fixture environment", Map.of(
                "NGWI_RUNTIME_EVIDENCE_ENABLED", "true",
                "NGWI_RUNTIME_EVIDENCE_DELIVERY", "storage",
                "BCR_RUNTIME_EVIDENCE_DELIVERY", "kafka")));
        sources.addFirst(new MapPropertySource("fixture file", Map.of("ngwi.catalog-path", "/existing/catalog")));

        new LegacyRuntimeProperties().postProcessEnvironment(environment, null);

        assertEquals("true", environment.getProperty("bcr.runtime.evidence.enabled"));
        assertEquals("kafka", environment.getProperty("bcr.runtime.evidence.delivery"));
        assertEquals("/existing/catalog", environment.getProperty("bcr.catalog-path"));
    }
}
