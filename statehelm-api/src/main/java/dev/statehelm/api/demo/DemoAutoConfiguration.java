package dev.statehelm.api.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.api.ExecutionCommands;
import dev.statehelm.api.StatehelmApiAutoConfiguration;
import dev.statehelm.api.StatehelmAuthProperties;
import dev.statehelm.api.StatehelmPersistenceAutoConfiguration;
import dev.statehelm.core.api.SfnRpcHandler;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Registers every demo guard; absent entirely unless {@code statehelm.demo.enabled=true}. */
@AutoConfiguration(after = {StatehelmApiAutoConfiguration.class, StatehelmPersistenceAutoConfiguration.class})
@ConditionalOnProperty(name = "statehelm.demo.enabled", havingValue = "true")
@EnableConfigurationProperties({DemoProperties.class, StatehelmAuthProperties.class})
public class DemoAutoConfiguration {

    @Bean
    public static DemoStartupValidator demoStartupValidator(DemoProperties demo, StatehelmAuthProperties auth,
                                                            Environment env) {
        return new DemoStartupValidator(demo, auth, env);
    }

    @Bean
    public DemoClientResolver demoClientResolver(DemoProperties demo) {
        return new DemoClientResolver(demo.trustCfHeader());
    }

    @Bean
    public DemoDefinitionGuard demoDefinitionGuard(DemoProperties demo, ObjectMapper mapper) {
        return new DemoDefinitionGuard(demo, mapper);
    }

    @Bean
    public DemoRunningCounter demoRunningCounter(JdbcClient jdbc) {
        return new DemoRunningCounter(jdbc);
    }

    /** Wraps the RPC handler so every guard applies; also forces startup validation first. */
    @Bean
    public static BeanPostProcessor demoRpcGuardPostProcessor(ObjectProvider<DemoProperties> props,
                                                              ObjectProvider<DemoDefinitionGuard> definitions,
                                                              ObjectProvider<DemoRunningCounter> running,
                                                              ObjectProvider<DemoStartupValidator> validator) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof SfnRpcHandler handler && !(bean instanceof DemoRpcGuard)) {
                    validator.getObject();
                    return new DemoRpcGuard(handler, props.getObject(), definitions.getObject(), running.getObject());
                }
                return bean;
            }
        };
    }

    @Bean
    public FilterRegistrationBean<DemoRequestFilter> demoRequestFilter(DemoClientResolver clients, DemoProperties demo,
                                                                       ObjectMapper mapper,
                                                                       ObjectProvider<ExecutionCommands> commands) {
        FilterRegistrationBean<DemoRequestFilter> reg =
                new FilterRegistrationBean<>(new DemoRequestFilter(clients, demo, mapper, commands::getObject));
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return reg;
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    public DemoPurgeJob demoPurgeJob(JdbcClient jdbc, PlatformTransactionManager txManager, DemoProperties demo,
                                     ObjectProvider<Clock> clock) {
        return new DemoPurgeJob(jdbc, new TransactionTemplate(txManager), demo,
                clock.getIfAvailable(Clock::systemUTC));
    }
}
