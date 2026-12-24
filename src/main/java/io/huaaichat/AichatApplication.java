package io.huaaichat;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

@SpringBootApplication
public class AichatApplication {
    public static void main(String[] args) {
        SpringApplication.run(AichatApplication.class, args);
    }

    @Bean
    AichatRole aichatRole(Environment environment) {
        return AichatRole.from(environment);
    }
}
