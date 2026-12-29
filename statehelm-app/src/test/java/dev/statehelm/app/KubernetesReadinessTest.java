package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Metrics, probes and graceful shutdown of the whole application. Each test starts the application
 * itself, because it stops the application or its database.
 */
class KubernetesReadinessTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<ConfigurableApplicationContext> apps = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch called = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer target;

    @BeforeEach
    void startDependencies() throws IOException {
        pg.start();
        target = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        target.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        target.createContext("/slow", exchange -> {
            calls.incrementAndGet();
            called.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        target.start();
    }

    @AfterEach
    void stopEverything() {
        release.countDown();
        apps.forEach(ConfigurableApplicationContext::close);
        target.stop(0);
        pg.stop();
    }

    private ConfigurableApplicationContext startApp(String... extra) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + pg.getJdbcUrl(),
                "--spring.datasource.username=" + pg.getUsername(),
                "--spring.datasource.password=" + pg.getPassword(),
                "--spring.datasource.hikari.connection-timeout=1000",
                "--statehelm.metrics.sample-interval-seconds=1",
                "--statehelm.targets.allow-private-addresses=true"));
        args.addAll(List.of(extra));
        ConfigurableApplicationContext app =
                new SpringApplicationBuilder(StatehelmApplication.class).run(args.toArray(String[]::new));
        apps.add(app);
        return app;
    }

    private static String base(ConfigurableApplicationContext app) {
        return "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
    }

    private HttpResponse<String> get(ConfigurableApplicationContext app, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base(app) + path)).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode rpc(ConfigurableApplicationContext app, String action, String json) throws Exception {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(base(app) + "/"))
                .header("Content-Type", "application/x-amz-json-1.0")
                .header("X-Amz-Target", "AWSStepFunctions." + action)
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return MAPPER.readTree(res.body());
    }

    /** Creates a machine that calls the blocking target and starts it; returns the execution ARN. */
    private String startSlowExecution(ConfigurableApplicationContext app) throws Exception {
        String definition = """
                {"StartAt":"Call","States":{
                  "Call":{"Type":"Task","Resource":"http://127.0.0.1:%d/slow","Next":"Done"},
                  "Done":{"Type":"Succeed"}}}""".formatted(target.getAddress().getPort());
        String machine = rpc(app, "CreateStateMachine", MAPPER.createObjectNode().put("name", "slow")
                .put("definition", definition).put("roleArn", "arn:aws:iam::123456789012:role/test").toString())
                .get("stateMachineArn").asText();
        return rpc(app, "StartExecution", MAPPER.createObjectNode().put("stateMachineArn", machine)
                .put("input", "{}").toString()).get("executionArn").asText();
    }

    private String status(ConfigurableApplicationContext app, String arn) throws Exception {
        return rpc(app, "DescribeExecution", "{\"executionArn\":\"" + arn + "\"}").get("status").asText();
    }

    /** Value of the first sample whose line starts with {@code series}, or null when there is none. */
    private Double metric(ConfigurableApplicationContext app, String series) throws Exception {
        return get(app, "/actuator/prometheus").body().lines()
                .filter(l -> l.startsWith(series))
                .map(l -> Double.valueOf(l.substring(l.lastIndexOf(' ') + 1)))
                .findFirst().orElse(null);
    }

    @Test
    void customMetricsAreScrapedAndTheGaugesTurnToNanWhenPostgresIsDown() throws Exception {
        var app = startApp();
        await().atMost(Duration.ofSeconds(10)).until(() -> Double.valueOf(0).equals(metric(app, "statehelm_steps_in_flight ")));
        assertThat(metric(app, "statehelm_steps_pending ")).isZero();
        assertThat(metric(app, "statehelm_leases_expired_total ")).isZero();

        String arn = startSlowExecution(app);
        await().atMost(Duration.ofSeconds(10)).until(() -> Double.valueOf(1).equals(metric(app, "statehelm_steps_in_flight ")));
        release.countDown();
        await().atMost(Duration.ofSeconds(10)).until(() -> "SUCCEEDED".equals(status(app, arn)));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            String series = "{outcome=\"succeeded\",state_type=\"Task\"";
            assertThat(metric(app, "statehelm_step_duration_seconds_count" + series + "}")).isEqualTo(1);
            assertThat(metric(app, "statehelm_step_duration_seconds_bucket" + series + ",le=\"+Inf\"}")).isEqualTo(1);
            assertThat(metric(app, "statehelm_step_duration_seconds_sum" + series + "}")).isPositive();
        });

        pg.stop();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(metric(app, "statehelm_steps_pending ")).isNaN();
            assertThat(metric(app, "statehelm_steps_in_flight ")).isNaN();
        });
        assertThat(metric(app, "statehelm_leases_expired_total ")).isZero();
    }

    @Test
    void probesStayUpWithoutPostgresUnlessReadinessIsConfiguredToCheckIt() throws Exception {
        var byDefault = startApp();
        var checksDb = startApp("--management.endpoint.health.group.readiness.include=readinessState,db");
        for (var app : List.of(byDefault, checksDb)) {
            assertThat(get(app, "/actuator/health/liveness").statusCode()).isEqualTo(200);
            assertThat(get(app, "/actuator/health/readiness").statusCode()).isEqualTo(200);
        }

        pg.stop();
        await().atMost(Duration.ofSeconds(20)).until(() -> get(byDefault, "/actuator/health").statusCode() == 503);
        assertThat(get(byDefault, "/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(get(byDefault, "/actuator/health/readiness").statusCode()).isEqualTo(200);
        assertThat(get(checksDb, "/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(get(checksDb, "/actuator/health/readiness").statusCode()).isEqualTo(503);
    }

    @Test
    void shutdownRefusesTrafficCommitsTheRunningStepAndLeavesTheRestToTheNextReplica() throws Exception {
        var first = startApp();
        String arn = startSlowExecution(first);
        assertThat(called.await(10, TimeUnit.SECONDS)).isTrue();
        var stream = http.send(HttpRequest.newBuilder(URI.create(base(first) + "/api/executions/" + arn + "/events")).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        ApplicationAvailability availability = first.getBean(ApplicationAvailability.class);
        assertThat(availability.getReadinessState()).isEqualTo(ReadinessState.ACCEPTING_TRAFFIC);

        var closing = CompletableFuture.runAsync(first::close);
        await().atMost(Duration.ofSeconds(5)).until(
                () -> availability.getReadinessState() == ReadinessState.REFUSING_TRAFFIC);
        // The open event stream is ended early, so it cannot hold up the shutdown.
        assertThat(CompletableFuture.supplyAsync(() -> readAll(stream)).get(5, TimeUnit.SECONDS))
                .contains("event:connected").doesNotContain("event:end");
        Thread.sleep(500);
        assertThat(closing).as("shutdown waits for the running step").isNotDone();

        release.countDown();
        closing.get(10, TimeUnit.SECONDS);

        var second = startApp();
        await().atMost(Duration.ofSeconds(10)).until(() -> "SUCCEEDED".equals(status(second, arn)));
        assertThat(calls).as("the target was called once").hasValue(1);
    }

    @Test
    void shutdownIsBoundedWhenAStepDoesNotFinishAndTheStepIsRecovered() throws Exception {
        var first = startApp("--statehelm.engine.drain-seconds=1");
        String arn = startSlowExecution(first);
        assertThat(called.await(10, TimeUnit.SECONDS)).isTrue();

        CompletableFuture.runAsync(first::close).get(15, TimeUnit.SECONDS);
        release.countDown();

        var second = startApp("--statehelm.engine.reaper-interval-seconds=1");
        assertThat(status(second, arn)).isEqualTo("RUNNING");
        try (var c = pg.createConnection(""); var s = c.createStatement()) {
            assertThat(s.executeUpdate("UPDATE step_jobs SET lease_until = NOW() - INTERVAL '1 second' "
                    + "WHERE status = 'IN_FLIGHT'")).isEqualTo(1);
        }
        await().atMost(Duration.ofSeconds(15)).until(() -> "SUCCEEDED".equals(status(second, arn)));
        assertThat(metric(second, "statehelm_leases_expired_total ")).isEqualTo(1);
        assertThat(calls).hasValue(2);
    }

    private static String readAll(HttpResponse<java.io.InputStream> response) {
        try (var in = response.body()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
