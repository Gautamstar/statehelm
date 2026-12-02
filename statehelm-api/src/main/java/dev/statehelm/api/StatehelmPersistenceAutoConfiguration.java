package dev.statehelm.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.api.store.ArnSupport;
import dev.statehelm.api.store.DeletingStateMachineFinalizer;
import dev.statehelm.api.store.ExecutionStore;
import dev.statehelm.api.store.StateMachineStore;
import dev.statehelm.core.api.AslDefinitionCompiler;
import dev.statehelm.core.api.SfnRpcHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Registers the Postgres-backed RPC handler when a {@link JdbcClient} is available. */
@AutoConfiguration(before = StatehelmApiAutoConfiguration.class, after = JdbcClientAutoConfiguration.class)
@ConditionalOnBean(JdbcClient.class)
public class StatehelmPersistenceAutoConfiguration {

    static final String ACCOUNT_ID = "123456789012";

    @Bean
    @ConditionalOnMissingBean(ExecutionCommands.class)
    public ExecutionCommands notImplementedExecutionCommands() {
        return new NotImplementedExecutionCommands();
    }

    @Bean
    @ConditionalOnMissingBean(StateMachineStore.class)
    public StateMachineStore stateMachineStore(JdbcClient jdbc, PlatformTransactionManager txManager,
                                               ObjectMapper mapper, ObjectProvider<AslDefinitionCompiler> compiler,
                                               ObjectProvider<StatehelmAuthProperties> auth) {
        StatehelmAuthProperties props = auth.getIfAvailable(StatehelmAuthProperties::defaults);
        ArnSupport arns = new ArnSupport(props.region(), ACCOUNT_ID);
        return new StateMachineStore(jdbc, new TransactionTemplate(txManager), mapper,
                compiler.getIfAvailable(), arns);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnMissingBean(DeletingStateMachineFinalizer.class)
    public DeletingStateMachineFinalizer deletingStateMachineFinalizer(StateMachineStore machines) {
        return new DeletingStateMachineFinalizer(machines);
    }

    @Bean
    @ConditionalOnMissingBean(SfnRpcHandler.class)
    public SfnRpcHandler postgresSfnRpcHandler(JdbcClient jdbc, ObjectMapper mapper,
                                               ObjectProvider<StatehelmAuthProperties> auth,
                                               StateMachineStore machines, ExecutionCommands commands) {
        StatehelmAuthProperties props = auth.getIfAvailable(StatehelmAuthProperties::defaults);
        ArnSupport arns = new ArnSupport(props.region(), ACCOUNT_ID);
        return new PostgresSfnRpcHandler(machines, new ExecutionStore(jdbc, mapper, arns, machines, commands));
    }
}
