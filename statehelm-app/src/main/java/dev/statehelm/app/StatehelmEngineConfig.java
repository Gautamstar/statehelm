package dev.statehelm.app;

import dev.statehelm.api.ExecutionCommands;
import dev.statehelm.engine.EngineConfig;
import dev.statehelm.engine.ExecutionEngine;
import dev.statehelm.targets.HttpTaskInvoker;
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
    public SsrfGuard ssrfGuard() {
        return new SsrfGuard();
    }

    /** No AWS SDK adapter yet, so SQS tasks fail with a clear error until one is supplied. */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public SqsPort sqsPort() {
        return (queueUrl, body) -> {
            throw new UnsupportedOperationException("No SQS adapter configured");
        };
    }

    @Bean
    public TaskInvoker taskInvoker(SsrfGuard guard, SqsPort sqs) {
        return new TaskInvokerRouter(new HttpTaskInvoker(guard), new SqsTaskInvoker(sqs));
    }

    @Bean
    public EngineConfig engineConfig() {
        return EngineConfig.defaults();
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
