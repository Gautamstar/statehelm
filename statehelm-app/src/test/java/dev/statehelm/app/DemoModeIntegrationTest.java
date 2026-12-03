package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** Demo mode end to end on a real Postgres: seeding, the SSRF allowlist, built-in endpoints and caps. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "statehelm.demo.enabled=true",
            "statehelm.demo.allow-anonymous=true",
            "statehelm.demo.trust-cf-header=true",
            "statehelm.demo.starts-per-minute=1000",
            "statehelm.demo.creates-per-minute=1000",
            "statehelm.demo.max-running-per-client=1000",
            "statehelm.demo.max-running-total=1000",
        })
class DemoModeIntegrationTest extends DemoIntegrationBase {

    private String createMachine(String definition) throws Exception {
        String name = "t-" + UUID.randomUUID().toString().substring(0, 8);
        Resp r = rpc("CreateStateMachine", machineJson(name, definition), uniqueClient());
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return name;
    }

    private static String task(String resource, String extra) {
        return "{\"StartAt\":\"T\",\"TimeoutSeconds\":60,\"States\":{\"T\":{\"Type\":\"Task\",\"Resource\":\""
                + resource + "\"" + extra + ",\"End\":true}}}";
    }

    // ---- seeding -------------------------------------------------------------------------------

    @Test
    void seedsTheThreeExampleMachines() throws Exception {
        JsonNode list = rpc("ListStateMachines", "{}", uniqueClient()).body();
        List<String> names = StreamSupport.stream(list.path("stateMachines").spliterator(), false)
                .map(n -> n.path("name").asText()).collect(Collectors.toList());
        assertThat(names).contains("demo-linear", "demo-choice", "demo-parallel-catch");
    }

    @Test
    void seededMachinesCannotBeUpdatedOrDeleted() throws Exception {
        String arn = arnOf("demo-linear");
        Resp update = rpc("UpdateStateMachine", "{\"stateMachineArn\":\"" + arn + "\",\"roleArn\":\"" + ROLE + "\"}",
                uniqueClient());
        Resp delete = rpc("DeleteStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}", uniqueClient());
        assertThat(update.status()).isEqualTo(400);
        assertThat(update.type()).isEqualTo("AccessDeniedException");
        assertThat(delete.status()).isEqualTo(400);
        assertThat(delete.type()).isEqualTo("AccessDeniedException");
        assertThat(rpc("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}", uniqueClient()).status())
                .isEqualTo(200);
    }

    // ---- built-in endpoints through the normal invoker + SSRF path -----------------------------

    @Test
    void seededLinearMachineSucceedsThroughTheBuiltInEndpoints() throws Exception {
        JsonNode done = runToCompletion("demo-linear", "{\"who\":\"test\"}");
        assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
        assertThat(done.path("output").asText()).contains("\"who\": \"test\"").contains("delayedMillis");
    }

    @Test
    void seededChoiceMachineBranchesOnInput() throws Exception {
        assertThat(runToCompletion("demo-choice", "{\"amount\":500}").path("output").asText())
                .contains("delayedMillis");
        assertThat(runToCompletion("demo-choice", "{\"amount\":5}").path("output").asText()).contains("approval");
    }

    @Test
    void seededParallelMachineRecoversFromTheFailingBranch() throws Exception {
        JsonNode done = runToCompletion("demo-parallel-catch", "{}");
        assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
        assertThat(done.path("output").asText()).contains("recovered");
    }

    @Test
    void callbackTokenEndpointCompletesAWaitForTaskTokenTask() throws Exception {
        String name = createMachine(task(base() + "/demo/callback-token.waitForTaskToken", ",\"TimeoutSeconds\":30"));
        JsonNode done = runToCompletion(name, "{}");
        assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
        assertThat(done.path("output").asText()).contains("callback");
    }

    @Test
    void failEndpointFailsTheTask() throws Exception {
        JsonNode done = runToCompletion(createMachine(task(base() + "/demo/fail", "")), "{}");
        assertThat(done.path("status").asText()).isEqualTo("FAILED");
        assertThat(done.path("error").asText()).isEqualTo("States.TaskFailed");
    }

    // ---- SSRF: everything not allowlisted fails before DNS --------------------------------------

    private void assertTargetDenied(String resource) throws Exception {
        JsonNode done = runToCompletion(createMachine(task(resource, "")), "{}");
        assertThat(done.path("status").asText()).as(resource).isEqualTo("FAILED");
        assertThat(done.path("error").asText()).as(resource).isEqualTo("States.TaskFailed");
        assertThat(done.path("cause").asText()).as(resource).isEqualTo("target not allowed in demo mode");
    }

    @Test
    void metadataAddressIsDenied() throws Exception {
        assertTargetDenied("http://169.254.169.254/latest/meta-data/");
    }

    @Test
    void loopbackOnOtherPathsAndAliasesIsDenied() throws Exception {
        assertTargetDenied("http://127.0.0.1:" + port + "/actuator/prometheus");
        assertTargetDenied("http://127.0.0.1:" + port + "/");
        assertTargetDenied("http://localhost:" + port + "/demo/echo");
        assertTargetDenied("http://[::1]:" + port + "/demo/echo");
        assertTargetDenied("http://127.0.0.1:" + (port + 1) + "/demo/echo");
    }

    @Test
    void arbitraryPublicHostIsDeniedWhenAllowlistIsEmpty() throws Exception {
        assertTargetDenied("https://example.com/");
    }

    @Test
    void sqsIsDisabled() throws Exception {
        assertTargetDenied("https://sqs.us-east-1.amazonaws.com/123456789012/queue");
    }

    // ---- built-in endpoints are not reachable from outside --------------------------------------

    @Test
    void demoEndpointsRefuseRequestsThatCameThroughAProxy() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        HttpRequest direct = HttpRequest.newBuilder(URI.create(base() + "/demo/echo")).GET().build();
        HttpRequest proxied = HttpRequest.newBuilder(URI.create(base() + "/demo/echo"))
                .header("CF-Connecting-IP", "198.51.100.7").GET().build();
        HttpRequest forwarded = HttpRequest.newBuilder(URI.create(base() + "/demo/echo"))
                .header("X-Forwarded-For", "198.51.100.7").GET().build();
        assertThat(http.send(direct, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        assertThat(http.send(proxied, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
        assertThat(http.send(forwarded, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
    }

    // ---- size and shape caps --------------------------------------------------------------------

    private Resp create(String definition) throws Exception {
        return rpc("CreateStateMachine", machineJson("c-" + UUID.randomUUID().toString().substring(0, 8), definition),
                uniqueClient());
    }

    private void assertInvalid(String definition, String fragment) throws Exception {
        Resp r = create(definition);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(400);
        assertThat(r.type()).isEqualTo("InvalidDefinition");
        assertThat(r.body().toString()).contains(fragment);
    }

    @Test
    void oversizedDefinitionIsRejected() throws Exception {
        String padding = "x".repeat(33_000);
        assertInvalid("{\"Comment\":\"" + padding + "\",\"StartAt\":\"A\",\"TimeoutSeconds\":10,\"States\":{"
                + "\"A\":{\"Type\":\"Succeed\"}}}", "32768");
    }

    @Test
    void tooManyStatesAreRejected() throws Exception {
        StringBuilder states = new StringBuilder();
        for (int i = 0; i < 26; i++) {
            states.append("\"S").append(i).append("\":{\"Type\":\"Pass\",")
                    .append(i == 25 ? "\"End\":true" : "\"Next\":\"S" + (i + 1) + "\"").append("},");
        }
        states.setLength(states.length() - 1);
        assertInvalid("{\"StartAt\":\"S0\",\"TimeoutSeconds\":10,\"States\":{" + states + "}}", "25 states");
    }

    @Test
    void tooManyParallelBranchesAreRejected() throws Exception {
        String branch = "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}";
        String branches = String.join(",", Collections.nCopies(11, branch));
        assertInvalid("{\"StartAt\":\"F\",\"TimeoutSeconds\":10,\"States\":{\"F\":{\"Type\":\"Parallel\","
                + "\"Branches\":[" + branches + "],\"End\":true}}}", "10 Parallel branches");
    }

    @Test
    void waitsAndTimeoutsAboveTheCapAreRejected() throws Exception {
        assertInvalid("{\"StartAt\":\"W\",\"TimeoutSeconds\":10,\"States\":{\"W\":{\"Type\":\"Wait\","
                + "\"Seconds\":61,\"End\":true}}}", "Wait Seconds is capped at 60");
        assertInvalid("{\"StartAt\":\"W\",\"TimeoutSeconds\":121,\"States\":{\"W\":{\"Type\":\"Succeed\"}}}",
                "state machine TimeoutSeconds is capped at 120");
        assertInvalid(task(base() + "/demo/echo", ",\"TimeoutSeconds\":121"), "task TimeoutSeconds is capped at 120");
        assertInvalid("{\"StartAt\":\"W\",\"States\":{\"W\":{\"Type\":\"Succeed\"}}}", "requires a top-level");
    }

    @Test
    void mapItemsAboveTheCapAreRejected() throws Exception {
        String items = IntStream.range(0, 21).mapToObj(Integer::toString)
                .collect(Collectors.joining(","));
        assertInvalid("{\"StartAt\":\"M\",\"TimeoutSeconds\":10,\"States\":{\"M\":{\"Type\":\"Map\",\"Items\":[" + items
                + "],\"ItemProcessor\":{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}},"
                + "\"End\":true}}}", "20 Map items");
    }

    @Test
    void oversizedInputAndLongInputArraysAreRejected() throws Exception {
        String client = uniqueClient();
        Resp big = start("demo-linear", "{\"blob\":\"" + "x".repeat(65_600) + "\"}", client);
        assertThat(big.status()).isEqualTo(400);
        assertThat(big.type()).isEqualTo("ValidationException");
        String items = IntStream.range(0, 21).mapToObj(Integer::toString)
                .collect(Collectors.joining(","));
        Resp arr = start("demo-linear", "{\"items\":[" + items + "]}", client);
        assertThat(arr.status()).isEqualTo(400);
        assertThat(arr.type()).isEqualTo("ValidationException");
    }

    @Test
    void validDefinitionsStillPass() throws Exception {
        Resp r = create("{\"StartAt\":\"A\",\"TimeoutSeconds\":30,\"States\":{\"A\":{\"Type\":\"Wait\","
                + "\"Seconds\":60,\"End\":true}}}");
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
    }
}
