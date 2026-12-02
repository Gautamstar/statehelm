package dev.statehelm.app;

import dev.statehelm.api.ExecutionCommands;
import dev.statehelm.engine.EngineConfig;
import dev.statehelm.engine.ExecutionEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.targets.DemoTargetPolicy;
import dev.statehelm.targets.HttpTaskInvoker;
import dev.statehelm.targets.InvocationResult;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import dev.statehelm.targets.SqsPort;
import dev.statehelm.targets.SqsTaskInvoker;
import dev.statehelm.targets.SsrfGuard;
import dev.statehelm.targets.TaskInvoker;
import dev.statehelm.targets.TaskInvokerRouter;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the durable engine and task invokers into the application. */
@Configuration
@ConditionalOnProperty(name = "statehelm.engine.enabled", havingValue = "true", matchIfMissing = true)
public class StatehelmEngineConfig {

    @Bean
    public SsrfGuard ssrfGuard(
            @org.springframework.beans.factory.annotation.Value("${statehelm.targets.allow-private-addresses:false}") boolean allowPrivate,
            @org.springframework.beans.factory.annotation.Value("${statehelm.demo.enabled:false}") boolean demo) {
        if (demo && allowPrivate) {
            throw new IllegalStateException("statehelm.demo.enabled=true cannot be combined with "
                    + "statehelm.targets.allow-private-addresses=true");
        }
        return new SsrfGuard(allowPrivate);
    }

    @Bean
    public TaskInvoker taskInvoker(SsrfGuard guard, ObjectProvider<SqsPort> sqsPort, Environment env) {
        if (!env.getProperty("statehelm.demo.enabled", Boolean.class, false)) {
            return new TaskInvokerRouter(new HttpTaskInvoker(guard), new SqsTaskInvoker(sqsPort.getIfAvailable(StatehelmEngineConfig::noSqsAdapter)));
        }
        return demoInvoker(guard, env);
    }

    /** Used when statehelm.sqs.enabled is false: SQS tasks fail with a clear error. */
    private static SqsPort noSqsAdapter() {
        return (queueUrl, body) -> {
            throw new UnsupportedOperationException("No SQS adapter configured (set statehelm.sqs.enabled=true)");
        };
    }

    /**
     * Demo mode: HTTP targets must pass {@link DemoTargetPolicy} (built-in endpoints or the configured
     * allowlist) before any DNS lookup, and SQS is switched off.
     */
    private static TaskInvoker demoInvoker(SsrfGuard guard, Environment env) {
        List<String> hosts = Binder.get(env).bind("statehelm.demo.allowed-hosts", Bindable.listOf(String.class))
                .orElse(List.of());
        DemoTargetPolicy policy = new DemoTargetPolicy(() -> selfPort(env), Set.copyOf(hosts));
        TaskInvoker sqsOff = request -> new InvocationResult.Failure(
                HttpTaskInvoker.ERROR_TASK_FAILED, DemoTargetPolicy.DENIED_MESSAGE);
        return new TaskInvokerRouter(
                new HttpTaskInvoker(guard, HttpTaskInvoker.DEFAULT_MAX_RESPONSE_BYTES, new ObjectMapper(), policy), sqsOff);
    }

    /** The port the embedded server actually listens on (assigned after startup when configured as 0). */
    static int selfPort(Environment env) {
        Integer actual = env.getProperty("local.server.port", Integer.class);
        return actual != null ? actual : env.getProperty("server.port", Integer.class, 8080);
    }

    @Bean
    public EngineConfig engineConfig(
            @org.springframework.beans.factory.annotation.Value("${statehelm.engine.lease-seconds:30}") long leaseSeconds,
            @org.springframework.beans.factory.annotation.Value("${statehelm.engine.reaper-interval-seconds:10}") long reaperSeconds) {
        EngineConfig d = EngineConfig.defaults();
        return new EngineConfig(d.workerId(), d.batchSize(), d.maxConcurrentSteps(),
                java.time.Duration.ofSeconds(leaseSeconds), d.pollInterval(), d.defaultTaskTimeout(),
                java.time.Duration.ofSeconds(reaperSeconds), d.maxStepClaims());
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    public ExecutionEngine executionEngine(DataSource dataSource, TaskInvoker invoker, EngineConfig config) {
        return new ExecutionEngine(dataSource, invoker, config);
    }

    @Bean
    public ExecutionCommands executionCommands(ExecutionEngine engine) {
        return new EngineExecutionCommands(engine);
    }
}
