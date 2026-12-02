package dev.statehelm.app;

import dev.statehelm.api.store.StateMachineStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Demo-mode application wiring: seeds the example machines. Inactive unless {@code statehelm.demo.enabled=true}. */
@Configuration
@ConditionalOnProperty(name = "statehelm.demo.enabled", havingValue = "true")
public class DemoConfig {

    @Bean
    public DemoSeeder demoSeeder(StateMachineStore machines, Environment env) {
        return new DemoSeeder(machines, () -> StatehelmEngineConfig.selfPort(env),
                env.getProperty("statehelm.auth.region", "us-east-1"));
    }
}
