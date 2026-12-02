package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.statehelm.api.demo.DemoProperties;
import dev.statehelm.api.demo.DemoRpcGuard;
import dev.statehelm.core.api.SfnRpcHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

/** With demo.enabled unset (default false) no demo guard exists and the original behaviour is intact. */
@SpringBootTest(properties = {
        "statehelm.engine.enabled=false",
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration"
})
@AutoConfigureMockMvc
class DemoDisabledTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SfnRpcHandler handler;

    @Test
    void noDemoBeansAreRegistered() {
        assertThat(context.getBeansOfType(DemoProperties.class)).isEmpty();
        assertThat(context.getBeansOfType(DemoSeeder.class)).isEmpty();
        assertThat(handler).isNotInstanceOf(DemoRpcGuard.class);
    }

    @Test
    void demoEndpointsDoNotExist() throws Exception {
        mockMvc.perform(get("/demo/echo")).andExpect(status().isNotFound());
        mockMvc.perform(post("/demo/callback-token")).andExpect(status().isNotFound());
    }
}
