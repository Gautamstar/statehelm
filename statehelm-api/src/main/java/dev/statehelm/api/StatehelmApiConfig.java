package dev.statehelm.api;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration enabling Statehelm API properties and default infrastructure beans.
 */
@Configuration
@EnableConfigurationProperties(StatehelmAuthProperties.class)
public class StatehelmApiConfig {

    /**
     * Provides the UTC system {@link Clock} for SigV4 timestamp validation unless overridden in tests.
     */
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock statehelmClock() {
        return Clock.systemUTC();
    }
}
