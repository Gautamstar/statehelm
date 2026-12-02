package dev.statehelm.api.demo;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Demo-mode settings under {@code statehelm.demo}. With {@code enabled=false} (the default) none of
 * the demo guards are registered and behaviour is unchanged.
 *
 * @param enabled master switch
 * @param allowAnonymous must be set explicitly to run demo mode with {@code DEV_BYPASS} auth. The public
 *     deploy sets it because the Studio UI and the boto3 suite call the API without SigV4 credentials;
 *     the demo's protection comes from the guards in this package, not from authentication
 * @param allowedHosts extra HTTP Task hosts (exact host or host:port); empty means built-in endpoints only
 * @param trustCfHeader key rate limits on {@code CF-Connecting-IP}; only safe when every request
 *     arrives through Cloudflare, otherwise clients can spoof it, so the default is the remote address
 * @param ttl age after which demo-created state machines and executions are purged
 * @param startsPerMinute StartExecution budget per client
 * @param createsPerMinute CreateStateMachine budget per client
 * @param sseConnectsPerMinute SSE connection budget per client
 * @param maxDefinitionBytes largest accepted state machine definition
 * @param maxInputBytes largest accepted execution input
 * @param maxStates most states per machine (nested branches included)
 * @param maxMapItems most elements of any input array or static Map {@code Items} array
 * @param maxParallelBranches most branches per Parallel state
 * @param maxRunningTotal most RUNNING executions overall
 * @param maxRunningPerClient most RUNNING executions started by one client
 * @param maxWaitSeconds longest Wait
 * @param maxTimeoutSeconds largest machine or task TimeoutSeconds
 */
@ConfigurationProperties("statehelm.demo")
public record DemoProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("false") boolean allowAnonymous,
        @DefaultValue List<String> allowedHosts,
        @DefaultValue("false") boolean trustCfHeader,
        @DefaultValue("1h") Duration ttl,
        @DefaultValue("10") int startsPerMinute,
        @DefaultValue("6") int createsPerMinute,
        @DefaultValue("20") int sseConnectsPerMinute,
        @DefaultValue("32768") int maxDefinitionBytes,
        @DefaultValue("65536") int maxInputBytes,
        @DefaultValue("25") int maxStates,
        @DefaultValue("20") int maxMapItems,
        @DefaultValue("10") int maxParallelBranches,
        @DefaultValue("50") int maxRunningTotal,
        @DefaultValue("5") int maxRunningPerClient,
        @DefaultValue("60") int maxWaitSeconds,
        @DefaultValue("120") int maxTimeoutSeconds) {

    public DemoProperties {
        allowedHosts = allowedHosts == null ? List.of() : List.copyOf(allowedHosts);
        ttl = ttl == null ? Duration.ofHours(1) : ttl;
    }

    /** Defaults with demo mode switched on, for tests. */
    public static DemoProperties defaultsEnabled() {
        return new DemoProperties(true, true, List.of(), false, Duration.ofHours(1), 10, 6, 20, 32768, 65536, 25,
                20, 10, 50, 5, 60, 120);
    }
}
