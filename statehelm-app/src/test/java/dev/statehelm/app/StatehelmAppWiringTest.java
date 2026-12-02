package dev.statehelm.app;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "statehelm.engine.enabled=false",
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration"
})
@AutoConfigureMockMvc
class StatehelmAppWiringTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void createStateMachineRejectsInvalidAslDefinitionViaWiredCompiler() throws Exception {
        String body = """
                {
                  "name": "bad",
                  "definition": "{\\"States\\":{}}",
                  "roleArn": "arn:aws:iam::000000000000:role/R"
                }
                """;

        mockMvc.perform(post("/")
                        .contentType("application/x-amz-json-1.0")
                        .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                .andExpect(header().string("x-amzn-RequestId", not(blankOrNullString())))
                .andExpect(jsonPath("$.__type").value("InvalidDefinition"));
    }

    @Test
    void createStateMachineAcceptsValidAslDefinitionAndReachesNotImplementedStub() throws Exception {
        String body = """
                {
                  "name": "good",
                  "definition": "{\\"StartAt\\":\\"Done\\",\\"States\\":{\\"Done\\":{\\"Type\\":\\"Succeed\\"}}}",
                  "roleArn": "arn:aws:iam::000000000000:role/R"
                }
                """;

        mockMvc.perform(post("/")
                        .contentType("application/x-amz-json-1.0")
                        .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                        .content(body))
                .andExpect(status().isNotImplemented())
                .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                .andExpect(header().string("x-amzn-RequestId", not(blankOrNullString())))
                .andExpect(jsonPath("$.__type").value("NotImplementedException"));
    }

    @Test
    void actuatorHealthEndpointIsUp() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
