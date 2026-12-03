package local.bankscriptrepair.ngwi.api;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;

import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;
import local.bankscriptrepair.ngwi.supervision.RunSupervisor;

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
    RunSupervisor runSupervisor(BankScriptRegistry registry, Settings settings) throws IOException {
        return new RunSupervisor(registry, settings.runtime().configuration());
    }

    @ConfigurationProperties("ngwi")
    record Settings(Path catalogPath, Path artifactRoot, RuntimeSettings runtime, Map<String, BankScriptConfig> banks) {
        Settings {
            banks = banks == null ? Map.of() : Map.copyOf(banks);
        }
    }

    record RuntimeSettings(Path dockerExecutable, Path dockerSocket, Path seccompProfile, String network,
                           String imageId, Path journalDirectory, Integer capacity, Duration executionTimeout,
                           Duration cleanupTimeout, RunSupervisor.ResourceLimits resources) {
        RunSupervisor.Configuration configuration() {
            return new RunSupervisor.Configuration(dockerExecutable, dockerSocket, seccompProfile, network, imageId,
                    journalDirectory, capacity == null ? RunSupervisor.DEFAULT_CAPACITY : capacity,
                    executionTimeout == null ? Duration.ofSeconds(45) : executionTimeout,
                    cleanupTimeout == null ? Duration.ofSeconds(8) : cleanupTimeout,
                    resources == null ? RunSupervisor.ResourceLimits.DEFAULT : resources);
        }
    }
}
