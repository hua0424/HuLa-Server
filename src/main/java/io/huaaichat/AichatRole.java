package io.huaaichat;

import org.springframework.core.env.Environment;

import java.util.Locale;

public enum AichatRole {
    ALL,
    CORE,
    GATEWAY;

    public static final String PROPERTY = "aichat.role";

    public static AichatRole parse(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("aichat.role must be one of: all, core, gateway");
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "all" -> ALL;
            case "core" -> CORE;
            case "gateway" -> GATEWAY;
            default -> throw new IllegalArgumentException(
                    "Invalid aichat.role '" + raw + "' (expected: all, core, gateway)");
        };
    }

    public static AichatRole from(Environment environment) {
        if (!environment.containsProperty(PROPERTY)) {
            return ALL;
        }
        return parse(environment.getProperty(PROPERTY));
    }

    public boolean includes(AichatRole required) {
        return this == ALL || this == required;
    }

    public boolean isCore() {
        return includes(CORE);
    }

    public boolean isGateway() {
        return includes(GATEWAY);
    }
}
