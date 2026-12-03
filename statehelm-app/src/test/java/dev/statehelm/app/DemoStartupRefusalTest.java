package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Demo mode refuses to start in unsafe configurations. */
class DemoStartupRefusalTest extends DemoIntegrationBase {

    private ConfigurableApplicationContext run(String... extra) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0", "--statehelm.demo.enabled=true",
                "--spring.datasource.url=" + PG.getJdbcUrl(),
                "--spring.datasource.username=" + PG.getUsername(),
                "--spring.datasource.password=" + PG.getPassword()));
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(StatehelmApplication.class).web(WebApplicationType.NONE)
                .run(args.toArray(String[]::new));
    }

    private static String fullMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append('\n');
        }
        return sb.toString();
    }

    @Test
    void refusesDemoWithAllowPrivateAddresses() {
        assertThatThrownBy(() -> run("--statehelm.demo.allow-anonymous=true",
                "--statehelm.targets.allow-private-addresses=true"))
                .satisfies(e -> assertThat(fullMessage(e)).contains("allow-private-addresses"));
    }

    @Test
    void refusesDemoWithDevBypassUnlessAnonymousIsExplicit() {
        assertThatThrownBy(() -> run("--statehelm.auth.mode=DEV_BYPASS"))
                .satisfies(e -> assertThat(fullMessage(e)).contains("allow-anonymous"));
    }

    @Test
    void startsWithDevBypassWhenAnonymousIsExplicit() {
        try (ConfigurableApplicationContext ctx = run("--statehelm.demo.allow-anonymous=true")) {
            assertThat(ctx.isRunning()).isTrue();
        }
    }

    @Test
    void startsWithSigV4WithoutAnonymousFlag() {
        try (ConfigurableApplicationContext ctx = run("--statehelm.auth.mode=SIGV4")) {
            assertThat(ctx.isRunning()).isTrue();
        }
    }
}
