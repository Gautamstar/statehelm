package dev.statehelm.app;

import dev.statehelm.targets.SqsPort;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.SqsClientBuilder;

/**
 * Real AWS SQS adapter, active only when {@code statehelm.sqs.enabled=true}.
 *
 * <p>{@code @Order(HIGHEST_PRECEDENCE)} makes Spring parse this class before
 * {@link StatehelmEngineConfig}, so its {@code SqsPort} is registered first and the engine's
 * {@code @ConditionalOnMissingBean} stub backs off.
 */
@Configuration
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(name = "statehelm.sqs.enabled", havingValue = "true")
public class StatehelmSqsConfig {

    @Bean(destroyMethod = "close")
    public SqsClient sqsClient(
            @Value("${statehelm.region:${statehelm.auth.region:us-east-1}}") String region,
            @Value("${statehelm.sqs.endpoint:}") String endpoint) {
        SqsClientBuilder builder = SqsClient.builder()
                .region(Region.of(region))
                .httpClient(UrlConnectionHttpClient.create());
        if (!endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        return builder.build();
    }

    @Bean
    public SqsPort sqsPort(SqsClient client, @Value("${statehelm.sqs.endpoint:}") String endpoint) {
        return new AwsSqsPort(client, !endpoint.isBlank());
    }
}
