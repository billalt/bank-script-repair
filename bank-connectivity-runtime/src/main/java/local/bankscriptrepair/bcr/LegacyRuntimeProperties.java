package local.bankscriptrepair.bcr;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** Keeps older runtime configuration usable without letting aliases override BCR keys in the same source. */
public final class LegacyRuntimeProperties implements EnvironmentPostProcessor, Ordered {
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        var sources = environment.getPropertySources();
        for (var source : sources.stream().toList()) {
            if (!(source instanceof EnumerablePropertySource<?> properties)) continue;
            boolean systemEnvironment = source instanceof SystemEnvironmentPropertySource;
            String previous = systemEnvironment ? "NGWI_" : "ngwi.";
            String current = systemEnvironment ? "BCR_" : "bcr.";
            Map<String, Object> aliases = new LinkedHashMap<>();
            for (String name : properties.getPropertyNames()) {
                if (name.startsWith(previous)) {
                    String alias = current + name.substring(previous.length());
                    aliases.put(alias, properties.getProperty(name));
                }
            }
            if (!aliases.isEmpty()) {
                String name = source.getName() + "-bcr-compatibility";
                sources.addAfter(source.getName(), systemEnvironment
                        ? new SystemEnvironmentPropertySource(name, aliases) : new MapPropertySource(name, aliases));
            }
        }
    }
}
