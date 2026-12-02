package dev.statehelm.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Shared Postgres container and a tiny AWS JSON 1.0 client for demo-mode integration tests.
 *
 * <p>Every subclass starts its own Spring context with a real engine, and all of them poll the SAME
 * database. A cached context from an earlier class would keep claiming steps of later tests, and its
 * demo target policy (bound to its own server port) would refuse the later context's endpoints. So
 * each class closes its context when it finishes.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class DemoIntegrationBase {

    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    static final ObjectMapper MAPPER = new ObjectMapper();
    static final String ROLE = "arn:aws:iam::123456789012:role/test";

    static {
        PG.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PG::getJdbcUrl);
        registry.add("spring.datasource.username", PG::getUsername);
        registry.add("spring.datasource.password", PG::getPassword);
    }

    @Value("${local.server.port}")
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    /** Result of one RPC: HTTP status plus the parsed JSON body. */
    record Resp(int status, JsonNode body) {
        String type() {
            return body.path("__type").asText("");
        }
    }

    /** Calls an RPC as the given client (CF-Connecting-IP is honoured because tests set trust-cf-header). */
    Resp rpc(String action, String json, String clientIp) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                .header("Content-Type", "application/x-amz-json-1.0")
                .header("X-Amz-Target", "AWSStepFunctions." + action)
                .header("CF-Connecting-IP", clientIp)
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        return new Resp(res.statusCode(), MAPPER.readTree(res.body().isBlank() ? "{}" : res.body()));
    }

    static String uniqueClient() {
        return "203.0.113." + (1 + Math.abs(UUID.randomUUID().hashCode() % 250));
    }

    static String machineJson(String name, String definition) throws Exception {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("name", name)
                .put("definition", definition).put("roleArn", ROLE));
    }

    String arnOf(String name) {
        return "arn:aws:states:us-east-1:123456789012:stateMachine:" + name;
    }

    Resp start(String machineName, String input, String client) throws Exception {
        return rpc("StartExecution", MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("stateMachineArn", arnOf(machineName)).put("input", input)), client);
    }

    /** Polls DescribeExecution until the execution leaves RUNNING. */
    JsonNode awaitDone(String executionArn, String client) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode d = rpc("DescribeExecution", "{\"executionArn\":\"" + executionArn + "\"}", client).body();
            if (!"RUNNING".equals(d.path("status").asText())) {
                return d;
            }
            Thread.sleep(150);
        }
        throw new AssertionError("execution still RUNNING: " + executionArn);
    }

    JsonNode runToCompletion(String machineName, String input) throws Exception {
        String client = uniqueClient();
        Resp started = start(machineName, input, client);
        if (started.status() != 200) {
            throw new AssertionError("start failed: " + started.body());
        }
        return awaitDone(started.body().get("executionArn").asText(), client);
    }

    String base() {
        return "http://127.0.0.1:" + port;
    }
}
