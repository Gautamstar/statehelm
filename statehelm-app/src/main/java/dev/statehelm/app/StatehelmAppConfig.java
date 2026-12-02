package dev.statehelm.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.asl.AslCompiler;
import dev.statehelm.core.api.AslDefinitionCompiler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Application-level bean wiring across {@code statehelm-asl} and {@code statehelm-api}.
 */
@Configuration
public class StatehelmAppConfig {

    @Bean
    public AslDefinitionCompiler aslDefinitionCompiler(ObjectMapper objectMapper) {
        return new AslCompiler(objectMapper);
    }
}
