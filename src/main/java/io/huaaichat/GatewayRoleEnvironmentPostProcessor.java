package io.huaaichat;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

class GatewayRoleEnvironmentPostProcessor implements EnvironmentPostProcessor {
    private static final String EXCLUDE_KEY = "spring.autoconfigure.exclude";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        AichatRole role = AichatRole.from(environment);
        if (role != AichatRole.GATEWAY) {
            return;
        }
        Set<String> excludes = new LinkedHashSet<>();
        String existing = environment.getProperty(EXCLUDE_KEY);
        if (existing != null && !existing.isBlank()) {
            for (String item : existing.split(",")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    excludes.add(trimmed);
                }
            }
        }
        excludes.add(DataSourceAutoConfiguration.class.getName());
        excludes.add(FlywayAutoConfiguration.class.getName());
        environment.getPropertySources().addFirst(
                new MapPropertySource("aichatGatewayExcludes", Map.of(EXCLUDE_KEY, String.join(",", excludes))));
    }
}
