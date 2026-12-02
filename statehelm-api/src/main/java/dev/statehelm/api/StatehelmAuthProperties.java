package dev.statehelm.api;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration properties governing request authentication under {@code statehelm.auth}.
 *
 * @param mode authentication mode ({@link AuthMode#DEV_BYPASS} by default)
 * @param region expected AWS region in SigV4 credential scopes (default {@code "us-east-1"})
 * @param service expected AWS service name in SigV4 credential scopes (default {@code "states"})
 * @param maxClockSkewSeconds maximum tolerated clock skew in seconds (default {@code 300})
 * @param credentials map of {@code accessKeyId -> secretAccessKey}
 */
@ConfigurationProperties("statehelm.auth")
public record StatehelmAuthProperties(
        @DefaultValue("DEV_BYPASS") AuthMode mode,
        @DefaultValue("us-east-1") String region,
        @DefaultValue("states") String service,
        @DefaultValue("300") long maxClockSkewSeconds,
        Map<String, String> credentials
) {

    public static final String DEFAULT_REGION = "us-east-1";
    public static final String DEFAULT_SERVICE = "states";
    public static final long DEFAULT_MAX_CLOCK_SKEW_SECONDS = 300L;

    public StatehelmAuthProperties {
        mode = mode == null ? AuthMode.DEV_BYPASS : mode;
        region = (region == null || region.isBlank()) ? DEFAULT_REGION : region;
        service = (service == null || service.isBlank()) ? DEFAULT_SERVICE : service;
        if (maxClockSkewSeconds < 0) {
            throw new IllegalArgumentException("maxClockSkewSeconds must be >= 0");
        }
        credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
    }

    /**
     * Returns default development authentication settings ({@link AuthMode#DEV_BYPASS}).
     */
    public static StatehelmAuthProperties defaults() {
        return new StatehelmAuthProperties(
                AuthMode.DEV_BYPASS,
                DEFAULT_REGION,
                DEFAULT_SERVICE,
                DEFAULT_MAX_CLOCK_SKEW_SECONDS,
                Map.of()
        );
    }
}
