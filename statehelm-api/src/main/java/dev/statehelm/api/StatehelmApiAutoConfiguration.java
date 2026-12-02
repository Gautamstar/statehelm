package dev.statehelm.api;

import dev.statehelm.core.api.AslDefinitionCompiler;
import dev.statehelm.core.api.SfnRpcHandler;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Spring Boot auto-configuration registering Statehelm API configuration properties and fallback beans
 * after user-defined components have been scanned.
 */
@AutoConfiguration
@EnableConfigurationProperties(StatehelmAuthProperties.class)
public class StatehelmApiAutoConfiguration {

    /**
     * Registers the fallback M1 {@link SfnRpcHandler} when no engine or custom handler bean is present.
     */
    @Bean
    @ConditionalOnMissingBean(SfnRpcHandler.class)
    public SfnRpcHandler defaultSfnRpcHandler(ObjectProvider<AslDefinitionCompiler> provider) {
        return new DefaultSfnRpcHandler(provider);
    }

    /**
     * Provides the UTC system {@link Clock} for SigV4 timestamp validation unless overridden.
     */
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock statehelmClock() {
        return Clock.systemUTC();
    }
}
