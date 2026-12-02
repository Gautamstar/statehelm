package dev.statehelm.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Main Spring Boot entrypoint for Statehelm.
 */
@SpringBootApplication(scanBasePackages = "dev.statehelm")
public class StatehelmApplication {

    public static void main(String[] args) {
        SpringApplication.run(StatehelmApplication.class, args);
    }
}
