package dev.statehelm.api;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Minimal Spring Boot test application scanning {@code dev.statehelm.api} for standalone module tests.
 */
@SpringBootApplication(scanBasePackages = "dev.statehelm.api")
public class TestApiApplication {
}
