package dev.statehelm.customhandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
        classes = ComponentScannedCustomHandlerTest.ScannedHandlerTestApp.class,
        properties = "statehelm.auth.mode=DEV_BYPASS"
)
@AutoConfigureMockMvc
class ComponentScannedCustomHandlerTest {

    @SpringBootApplication(scanBasePackages = {"dev.statehelm.api", "dev.statehelm.customhandler"})
    static class ScannedHandlerTestApp {
    }

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void componentScannedCustomHandlerOverridesAutoConfiguredFallbackWithoutPrimary() throws Exception {
        Map<String, SfnRpcHandler> handlers = applicationContext.getBeansOfType(SfnRpcHandler.class);
        assertThat(handlers).hasSize(1);
        assertThat(handlers.values().iterator().next()).isInstanceOf(CustomComponentScannedRpcHandler.class);

        mockMvc.perform(post("/")
                        .contentType("application/x-amz-json-1.0")
                        .header("X-Amz-Target", SfnAction.LIST_STATE_MACHINES.targetHeader())
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("component-scanned-custom-handler"))
                .andExpect(jsonPath("$.action").value("ListStateMachines"));
    }
}
