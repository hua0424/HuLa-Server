package io.huaaichat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class PackageIsolationArchitectureTest {
    private static final Path MAIN_JAVA = Path.of("src/main/java/io/huaaichat");
    private static final List<String> WS_FORBIDDEN_IMPORTS = List.of(
            "io.huaaichat.api.",
            "java.sql.",
            "javax.sql.",
            "jdbc.",
            "transaction.",
            "flyway",
            "rocketmq",
            "minio",
            "attachment."
    );

    @Test
    void enforcesBidirectionalPackageIsolationAndNoLegacyChatRoutesOrLazy() throws IOException {
        Path wsDir = MAIN_JAVA.resolve("ws");
        Path apiDir = MAIN_JAVA.resolve("api");
        assertThat(Files.exists(apiDir.resolve("ChatRoutes.java"))).isFalse();

        List<Path> wsFiles = javaFiles(wsDir);
        List<Path> apiFiles = javaFiles(apiDir);
        assertThat(wsFiles).isNotEmpty();
        assertThat(apiFiles).isNotEmpty();

        List<String> violations = new ArrayList<>();
        for (Path file : wsFiles) {
            for (String line : Files.readAllLines(file)) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("import ")) continue;
                for (String forbidden : WS_FORBIDDEN_IMPORTS) {
                    if (trimmed.contains(forbidden)) {
                        violations.add(file + " -> forbidden import: " + trimmed);
                    }
                }
            }
        }
        for (Path file : apiFiles) {
            for (String line : Files.readAllLines(file)) {
                String trimmed = line.trim();
                if (trimmed.startsWith("import ") && trimmed.contains("io.netty.")) {
                    violations.add(file + " -> forbidden Netty import: " + trimmed);
                }
            }
        }
        for (Path file : javaFiles(MAIN_JAVA)) {
            for (String line : Files.readAllLines(file)) {
                String trimmed = line.trim();
                if (trimmed.contains("@Lazy") || trimmed.contains("org.springframework.context.annotation.Lazy")) {
                    violations.add(file + " -> forbidden @Lazy: " + trimmed);
                }
            }
        }
        assertThat(violations).isEmpty();
    }

    private static List<Path> javaFiles(Path root) throws IOException {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(path -> Files.isRegularFile(path) && path.toString().endsWith(".java"))
                    .sorted()
                    .toList();
        }
    }
}
