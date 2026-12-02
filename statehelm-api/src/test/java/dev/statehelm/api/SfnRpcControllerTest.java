package dev.statehelm.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.api.AslDefinitionCompiler;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;
import dev.statehelm.core.error.AslValidationException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class SfnRpcControllerTest {

    @Nested
    @SpringBootTest(
            classes = {TestApiApplication.class, DevBypassEchoHandlerTest.EchoConfig.class},
            properties = {
                    "statehelm.auth.mode=DEV_BYPASS"
            }
    )
    @AutoConfigureMockMvc
    class DevBypassEchoHandlerTest {

        @TestConfiguration
        static class EchoConfig {
            @Bean
            SfnRpcHandler testRpcHandler(ObjectMapper objectMapper) {
                return (action, requestBody) -> {
                    if (requestBody != null && requestBody.path("triggerInternalError").asBoolean(false)) {
                        throw new IllegalStateException("Sensitive internal database crash details");
                    }
                    ObjectNode out = objectMapper.createObjectNode();
                    out.put("action", action.actionName());
                    out.set("receivedBody", requestBody);
                    return out;
                };
            }
        }

        @Autowired
        private MockMvc mockMvc;

        @Autowired
        private ExecutionEventsSseController sseController;

        @ParameterizedTest
        @EnumSource(SfnAction.class)
        void all14ActionsRouteCleanlyInDevBypassMode(SfnAction action) throws Exception {
            MvcResult result = mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0; charset=utf-8")
                            .header("X-Amz-Target", action.targetHeader())
                            .content("{\"probe\":true}"))
                    .andExpect(status().isOk())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.action").value(action.actionName()))
                    .andExpect(jsonPath("$.receivedBody.probe").value(true))
                    .andReturn();

            String requestId = result.getResponse().getHeader("x-amzn-RequestId");
            assertThat(UUID.fromString(requestId)).isNotNull();
        }

        @Test
        void acceptApplicationJsonOnPostSucceedsWithout406AndReturnsAmzJsonContentType() throws Exception {
            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .accept(MediaType.APPLICATION_JSON)
                            .header("X-Amz-Target", SfnAction.LIST_STATE_MACHINES.targetHeader())
                            .content("{\"maxResults\":5}"))
                    .andExpect(status().isOk())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.action").value("ListStateMachines"))
                    .andExpect(jsonPath("$.receivedBody.maxResults").value(5));
        }

        @Test
        void unexpectedExceptionReturns500InternalFailureWithoutLeakingDetails() throws Exception {
            MvcResult result = mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("X-Amz-Target", SfnAction.LIST_STATE_MACHINES.targetHeader())
                            .content("{\"triggerInternalError\":true}"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("InternalFailure"))
                    .andExpect(jsonPath("$.message").value("Internal server error"))
                    .andReturn();

            assertThat(result.getResponse().getContentAsString()).doesNotContain("Sensitive internal");
        }

        @Test
        void unknownResourceReturns404AwsErrorInsteadOf500() throws Exception {
            mockMvc.perform(get("/unknown-route"))
                    .andExpect(status().isNotFound())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("UnknownOperationException"));
        }

        @Test
        void devBypassRejectsOversizedBodyOver1MbWith413AwsJsonError() throws Exception {
            byte[] oversized = new byte[BoundedCachedBodyRequestWrapper.DEFAULT_MAX_BODY_BYTES + 1];

            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("X-Amz-Target", SfnAction.CREATE_STATE_MACHINE.targetHeader())
                            .content(oversized))
                    .andExpect(status().isPayloadTooLarge())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("ValidationException"));
        }

        @Test
        @ExtendWith(OutputCaptureExtension.class)
        void logsStartupWarningWhenDevBypassIsActive(CapturedOutput output) {
            SigV4AuthFilter freshFilter = new SigV4AuthFilter(
                    StatehelmAuthProperties.defaults(),
                    new SigV4Verifier(StatehelmAuthProperties.defaults(), Clock.systemUTC()),
                    new ObjectMapper()
            );
            freshFilter.logStartupAuthModeWarning();

            assertThat(output.getOut()).contains("DEV_BYPASS");
        }

        @Test
        void emptyRequestBodyNormalizesToEmptyJsonObject() throws Exception {
            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("X-Amz-Target", SfnAction.LIST_STATE_MACHINES.targetHeader()))
                    .andExpect(status().isOk())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(jsonPath("$.action").value("ListStateMachines"))
                    .andExpect(jsonPath("$.receivedBody").isEmpty());
        }

        @Test
        void unknownOrMissingTargetReturnsUnknownOperationException() throws Exception {
            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("X-Amz-Target", "AWSStepFunctions.NonExistentOperation")
                            .content("{}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("UnknownOperationException"))
                    .andExpect(jsonPath("$.message").isNotEmpty());

            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .content("{}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("UnknownOperationException"));
        }

        @Test
        void malformedJsonAndUnsupportedMediaTypeReturnAwsFormattedErrors() throws Exception {
            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("X-Amz-Target", SfnAction.LIST_STATE_MACHINES.targetHeader())
                            .content("{broken-json"))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("ValidationException"))
                    .andExpect(jsonPath("$.message").value("Malformed JSON request body"));

            mockMvc.perform(post("/")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Amz-Target", SfnAction.LIST_STATE_MACHINES.targetHeader())
                            .content("{}"))
                    .andExpect(status().isUnsupportedMediaType())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("ValidationException"));
        }

        @Test
        void executionEventsSseEndpointReturnsEventStreamAndRejectsInvalidArn() throws Exception {
            String arn = "arn:aws:states:us-east-1:000000000000:execution:OrderFlow:run-1";

            MvcResult result = mockMvc.perform(get("/api/executions/{arn}/events", arn))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn();

            sseController.publishEvent(arn, "stateEntered", Map.of("state", "ValidateOrder"));

            String body = result.getResponse().getContentAsString();
            assertThat(body)
                    .contains("event:connected")
                    .contains("\"executionArn\":\"" + arn + "\"")
                    .contains("event:stateEntered")
                    .contains("\"state\":\"ValidateOrder\"");

            mockMvc.perform(get("/api/executions/{arn}/events", "arn:aws:states:us-east-1:000:execution:sm:e1")
                            .accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("InvalidArn"));
        }
    }

    @Nested
    @SpringBootTest(
            classes = {TestApiApplication.class, DefaultHandlerAndAslValidationTest.CompilerConfig.class},
            properties = {
                    "statehelm.auth.mode=DEV_BYPASS"
            }
    )
    @AutoConfigureMockMvc
    class DefaultHandlerAndAslValidationTest {

        @TestConfiguration
        static class CompilerConfig {
            @Bean
            AslDefinitionCompiler stubAslCompiler() {
                return definitionJson -> {
                    if (definitionJson.contains("INVALID_ASL")) {
                        throw new AslValidationException(List.of("Missing StartAt field", "States must not be empty"));
                    }
                    return null;
                };
            }
        }

        @Autowired
        private MockMvc mockMvc;

        @ParameterizedTest
        @EnumSource(SfnAction.class)
        void defaultHandlerReturns501NotImplementedForAll14Actions(SfnAction action) throws Exception {
            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("X-Amz-Target", action.targetHeader())
                            .content("{}"))
                    .andExpect(status().isNotImplemented())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("NotImplementedException"))
                    .andExpect(jsonPath("$.message").value("Action not implemented yet: " + action.actionName()));
        }

        @Test
        void createAndUpdateStateMachinePropagateAslValidationExceptionAsInvalidDefinition() throws Exception {
            String invalidRequest = "{\"name\":\"bad\",\"definition\":\"{\\\"INVALID_ASL\\\":true}\"}";

            for (SfnAction action : List.of(SfnAction.CREATE_STATE_MACHINE, SfnAction.UPDATE_STATE_MACHINE)) {
                mockMvc.perform(post("/")
                                .contentType("application/x-amz-json-1.0")
                                .header("X-Amz-Target", action.targetHeader())
                                .content(invalidRequest))
                        .andExpect(status().isBadRequest())
                        .andExpect(header().exists("x-amzn-RequestId"))
                        .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                        .andExpect(jsonPath("$.__type").value("InvalidDefinition"))
                        .andExpect(jsonPath("$.message").value("Missing StartAt field; States must not be empty"));
            }
        }
    }

    @Nested
    @SpringBootTest(
            classes = {TestApiApplication.class, SigV4ModeIntegrationTest.SigV4TestConfig.class},
            properties = {
                    "statehelm.auth.mode=SIGV4",
                    "statehelm.auth.region=us-east-1",
                    "statehelm.auth.service=states",
                    "statehelm.auth.max-clock-skew-seconds=300",
                    "statehelm.auth.credentials[AKIA_TEST_KEY]=super-secret-signing-key",
                    "management.endpoints.web.exposure.include=health"
            }
    )
    @AutoConfigureMockMvc
    class SigV4ModeIntegrationTest {

        private static final Instant FIXED_TIME = Instant.parse("2026-12-01T20:00:00Z");
        private static final String ACCESS_KEY = "AKIA_TEST_KEY";
        private static final String SECRET_KEY = "super-secret-signing-key";

        @TestConfiguration
        static class SigV4TestConfig {
            @Bean
            Clock fixedClock() {
                return Clock.fixed(FIXED_TIME, ZoneOffset.UTC);
            }

            @Bean
            SfnRpcHandler okHandler(ObjectMapper objectMapper) {
                return (action, requestBody) -> {
                    ObjectNode node = objectMapper.createObjectNode();
                    node.put("ok", true);
                    node.put("action", action.actionName());
                    node.set("echo", requestBody);
                    return node;
                };
            }
        }

        @Autowired
        private MockMvc mockMvc;

        @Test
        void blocksUnsignedAndInvalidRequestsWith403AwsError() throws Exception {
            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("Host", "localhost")
                            .header("X-Amz-Target", SfnAction.LIST_STATE_MACHINES.targetHeader())
                            .content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("MissingAuthenticationTokenException"));

            byte[] payload = "{\"maxResults\":5}".getBytes(StandardCharsets.UTF_8);
            SigV4Verifier.SigV4Request badSig = SigV4TestSigner.signRequest(
                    "POST",
                    "/",
                    null,
                    Map.of(
                            "Host", List.of("localhost"),
                            "Content-Type", List.of("application/x-amz-json-1.0"),
                            "X-Amz-Target", List.of(SfnAction.LIST_STATE_MACHINES.targetHeader())
                    ),
                    payload,
                    ACCESS_KEY,
                    "wrong-secret",
                    "us-east-1",
                    "states",
                    FIXED_TIME
            );

            MockHttpServletRequestBuilder badReqBuilder = post("/").content(payload);
            badSig.headers().forEach((name, values) -> values.forEach(v -> badReqBuilder.header(name, v)));

            mockMvc.perform(badReqBuilder)
                    .andExpect(status().isForbidden())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("InvalidSignatureException"));
        }

        @Test
        void allowsProperlySignedRequestAndPreservesCachedBodyForController() throws Exception {
            byte[] payload = "{\"stateMachineArn\":\"arn:aws:states:us-east-1:000000000000:stateMachine:Demo\"}"
                    .getBytes(StandardCharsets.UTF_8);

            Map<String, List<String>> baseHeaders = new LinkedHashMap<>();
            baseHeaders.put("Host", List.of("localhost"));
            baseHeaders.put("Content-Type", List.of("application/x-amz-json-1.0;charset=UTF-8"));
            baseHeaders.put("X-Amz-Target", List.of(SfnAction.DESCRIBE_STATE_MACHINE.targetHeader()));

            SigV4Verifier.SigV4Request signed = SigV4TestSigner.signRequest(
                    "POST",
                    "/",
                    null,
                    baseHeaders,
                    payload,
                    ACCESS_KEY,
                    SECRET_KEY,
                    "us-east-1",
                    "states",
                    FIXED_TIME
            );

            MockHttpServletRequestBuilder reqBuilder = post("/")
                    .contentType("application/x-amz-json-1.0;charset=UTF-8")
                    .content(payload);
            signed.headers().forEach((name, values) -> {
                if (!"content-type".equalsIgnoreCase(name)) {
                    values.forEach(v -> reqBuilder.header(name, v));
                }
            });

            mockMvc.perform(reqBuilder)
                    .andExpect(status().isOk())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.ok").value(true))
                    .andExpect(jsonPath("$.action").value("DescribeStateMachine"))
                    .andExpect(jsonPath("$.echo.stateMachineArn")
                            .value("arn:aws:states:us-east-1:000000000000:stateMachine:Demo"));
        }

        @Test
        void exemptsActuatorWhileRequiringSigV4AndValidArnOnSseEndpoint() throws Exception {
            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk());

            String validArn = "arn:aws:states:us-east-1:000000000000:execution:sm:e1";
            String ssePath = "/api/executions/" + validArn + "/events";

            // Unsigned SSE request -> 403 MissingAuthenticationTokenException
            mockMvc.perform(get(URI.create(ssePath)))
                    .andExpect(status().isForbidden())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("MissingAuthenticationTokenException"));

            // Signed SSE request with valid ARN -> 200 text/event-stream
            SigV4Verifier.SigV4Request signedSse = SigV4TestSigner.signRequest(
                    "GET",
                    ssePath,
                    null,
                    Map.of("Host", List.of("localhost")),
                    new byte[0],
                    ACCESS_KEY,
                    SECRET_KEY,
                    "us-east-1",
                    "states",
                    FIXED_TIME
            );
            MockHttpServletRequestBuilder signedSseBuilder = get(URI.create(ssePath));
            signedSse.headers().forEach((name, values) -> values.forEach(v -> signedSseBuilder.header(name, v)));

            mockMvc.perform(signedSseBuilder)
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));

            // Signed SSE request with invalid ARN -> 400 InvalidArn
            String invalidSsePath = "/api/executions/arn:aws:states:us-east-1:000:execution:sm:e1/events";
            SigV4Verifier.SigV4Request signedBadArn = SigV4TestSigner.signRequest(
                    "GET",
                    invalidSsePath,
                    null,
                    Map.of("Host", List.of("localhost")),
                    new byte[0],
                    ACCESS_KEY,
                    SECRET_KEY,
                    "us-east-1",
                    "states",
                    FIXED_TIME
            );
            MockHttpServletRequestBuilder badArnBuilder = get(URI.create(invalidSsePath));
            signedBadArn.headers().forEach((name, values) -> values.forEach(v -> badArnBuilder.header(name, v)));

            mockMvc.perform(badArnBuilder)
                    .andExpect(status().isBadRequest())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("InvalidArn"));
        }

        @Test
        void rejectsUnsignedOversizedRequestWith403AndSignedOversizedRequestWith413() throws Exception {
            byte[] oversized = new byte[BoundedCachedBodyRequestWrapper.DEFAULT_MAX_BODY_BYTES + 1024];

            // Unsigned >1 MB request fails pre-auth with 403 MissingAuthenticationTokenException
            mockMvc.perform(post("/")
                            .contentType("application/x-amz-json-1.0")
                            .header("Host", "localhost")
                            .header("X-Amz-Target", SfnAction.CREATE_STATE_MACHINE.targetHeader())
                            .content(oversized))
                    .andExpect(status().isForbidden())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("MissingAuthenticationTokenException"));

            // Signed >1 MB request passes pre-auth headers and is rejected with 413 ValidationException
            SigV4Verifier.SigV4Request signedOversized = SigV4TestSigner.signRequest(
                    "POST",
                    "/",
                    null,
                    Map.of(
                            "Host", List.of("localhost"),
                            "Content-Type", List.of("application/x-amz-json-1.0"),
                            "X-Amz-Target", List.of(SfnAction.CREATE_STATE_MACHINE.targetHeader())
                    ),
                    oversized,
                    ACCESS_KEY,
                    SECRET_KEY,
                    "us-east-1",
                    "states",
                    FIXED_TIME
            );
            MockHttpServletRequestBuilder signedOversizedBuilder = post("/")
                    .contentType("application/x-amz-json-1.0")
                    .content(oversized);
            signedOversized.headers().forEach((name, values) -> {
                if (!"content-type".equalsIgnoreCase(name)) {
                    values.forEach(v -> signedOversizedBuilder.header(name, v));
                }
            });

            mockMvc.perform(signedOversizedBuilder)
                    .andExpect(status().isPayloadTooLarge())
                    .andExpect(header().exists("x-amzn-RequestId"))
                    .andExpect(content().contentTypeCompatibleWith("application/x-amz-json-1.0"))
                    .andExpect(jsonPath("$.__type").value("ValidationException"));
        }
    }

    @Nested
    @SpringBootTest(
            classes = {TestApiApplication.class, SigV4ModeIntegrationTest.SigV4TestConfig.class},
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "statehelm.auth.mode=SIGV4",
                    "statehelm.auth.region=us-east-1",
                    "statehelm.auth.service=states",
                    "statehelm.auth.max-clock-skew-seconds=300",
                    "statehelm.auth.credentials[AKIA_WIRE_KEY]=wire-secret-signing-key"
            }
    )
    class RealTomcatSigV4WireTest {

        @LocalServerPort
        private int port;

        @Test
        void realHttpWireRequestSignedLikeBoto3SucceedsOnTomcat() throws Exception {
            Instant fixedTime = Instant.parse("2026-12-01T20:00:00Z");
            byte[] payload = "{\"maxResults\":25}".getBytes(StandardCharsets.UTF_8);
            String hostHeader = "localhost:" + port;

            Map<String, List<String>> baseHeaders = new LinkedHashMap<>();
            baseHeaders.put("Host", List.of(hostHeader));
            baseHeaders.put("Content-Type", List.of("application/x-amz-json-1.0"));
            baseHeaders.put("X-Amz-Target", List.of(SfnAction.LIST_STATE_MACHINES.targetHeader()));
            baseHeaders.put("X-Amz-Content-Sha256", List.of(SigV4Verifier.sha256Hex(payload)));

            SigV4Verifier.SigV4Request signed = SigV4TestSigner.signRequest(
                    "POST",
                    "/",
                    null,
                    baseHeaders,
                    payload,
                    "AKIA_WIRE_KEY",
                    "wire-secret-signing-key",
                    "us-east-1",
                    "states",
                    fixedTime
            );

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/"))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
            signed.headers().forEach((name, values) -> {
                if (!"host".equalsIgnoreCase(name)) {
                    values.forEach(v -> builder.header(name, v));
                }
            });

            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("x-amzn-RequestId")).isPresent();
            assertThat(response.headers().firstValue("Content-Type"))
                    .hasValueSatisfying(ct -> assertThat(ct).startsWith("application/x-amz-json-1.0"));
            assertThat(response.body()).contains("\"action\":\"ListStateMachines\"");
        }
    }
}
