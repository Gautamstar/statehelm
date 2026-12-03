package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** Rate limits and running-execution caps with deliberately tiny budgets. Clients are told apart by CF header. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "statehelm.demo.enabled=true",
            "statehelm.demo.allow-anonymous=true",
            "statehelm.demo.trust-cf-header=true",
            "statehelm.demo.starts-per-minute=3",
            "statehelm.demo.creates-per-minute=2",
            "statehelm.demo.sse-connects-per-minute=2",
            "statehelm.demo.max-running-per-client=2",
            "statehelm.demo.max-running-total=3",
        })
class DemoLimitsIntegrationTest extends DemoIntegrationBase {

    private static final String WAIT_30 = "{\"StartAt\":\"W\",\"TimeoutSeconds\":60,\"States\":{\"W\":{\"Type\":"
            + "\"Wait\",\"Seconds\":30,\"End\":true}}}";

    private String waitMachine() throws Exception {
        String name = "w-" + UUID.randomUUID().toString().substring(0, 8);
        Resp r = rpc("CreateStateMachine", machineJson(name, WAIT_30), uniqueClient());
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return name;
    }

    private void stopAll(List<String> arns, String client) throws Exception {
        for (String arn : arns) {
            rpc("StopExecution", "{\"executionArn\":\"" + arn + "\"}", client);
        }
    }

    @Test
    void createStateMachineIsRateLimitedPerClient() throws Exception {
        String client = uniqueClient();
        String def = "{\"StartAt\":\"A\",\"TimeoutSeconds\":10,\"States\":{\"A\":{\"Type\":\"Succeed\"}}}";
        assertThat(rpc("CreateStateMachine", machineJson("rl-" + UUID.randomUUID(), def), client).status())
                .isEqualTo(200);
        assertThat(rpc("CreateStateMachine", machineJson("rl-" + UUID.randomUUID(), def), client).status())
                .isEqualTo(200);
        Resp third = rpc("CreateStateMachine", machineJson("rl-" + UUID.randomUUID(), def), client);
        assertThat(third.status()).isEqualTo(400);
        assertThat(third.type()).isEqualTo("ThrottlingException");
        // another client has its own bucket
        assertThat(rpc("CreateStateMachine", machineJson("rl-" + UUID.randomUUID(), def), uniqueClientOtherThan(client))
                .status()).isEqualTo(200);
    }

    private String uniqueClientOtherThan(String other) {
        String c;
        do {
            c = uniqueClient();
        } while (c.equals(other));
        return c;
    }

    @Test
    void startExecutionIsRateLimitedPerClient() throws Exception {
        String client = uniqueClient();
        for (int i = 0; i < 3; i++) {
            Resp ok = start("demo-linear", "{}", client);
            assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);
            awaitDone(ok.body().get("executionArn").asText(), client); // stay under the running cap
        }
        Resp fourth = start("demo-linear", "{}", client);
        assertThat(fourth.status()).isEqualTo(400);
        assertThat(fourth.type()).isEqualTo("ThrottlingException");
    }

    @Test
    void runningExecutionsAreCappedPerClientAndOverall() throws Exception {
        String machine = waitMachine();
        String a = uniqueClient();
        String b = uniqueClientOtherThan(a);
        String c = uniqueClientOtherThan(b);
        List<String> started = new ArrayList<>();
        try {
            started.add(start(machine, "{}", a).body().get("executionArn").asText());
            started.add(start(machine, "{}", a).body().get("executionArn").asText());
            Resp perClient = start(machine, "{}", a);
            assertThat(perClient.type()).isEqualTo("ThrottlingException");
            assertThat(perClient.body().toString()).contains("per client");

            started.add(start(machine, "{}", b).body().get("executionArn").asText()); // total is now 3
            Resp global = start(machine, "{}", c);
            assertThat(global.type()).isEqualTo("ThrottlingException");
            assertThat(global.body().toString()).contains("global");
        } finally {
            stopAll(started, a);
        }
    }

    @Test
    void sseConnectsAreRateLimitedPerClient() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        String client = uniqueClient();
        String arn = "arn:aws:states:us-east-1:123456789012:execution:demo-linear:none";
        List<Integer> statuses = new ArrayList<>();
        String lastBody = "";
        for (int i = 0; i < 3; i++) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(base() + "/api/executions/" + arn + "/events"))
                    .header("CF-Connecting-IP", client).GET().build();
            // the stream may stay open when admitted, so read only the headers and close it
            HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            statuses.add(res.statusCode());
            if (res.statusCode() == 400) {
                lastBody = new String(res.body().readAllBytes());
            }
            res.body().close();
        }
        assertThat(statuses.get(0)).isNotEqualTo(400);
        assertThat(statuses.get(1)).isNotEqualTo(400);
        assertThat(statuses.get(2)).isEqualTo(400);
        assertThat(lastBody).contains("ThrottlingException");
    }
}
