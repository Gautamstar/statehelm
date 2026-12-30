package dev.statehelm.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.api.store.ExecutionStore;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/** End to end tests of the DB-backed SSE stream against Postgres 16 over a real HTTP server. */
@SpringBootTest(
        classes = {TestApiApplication.class, ExecutionEventsSseControllerTest.DbConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "statehelm.sse.poll-millis=40",
                "statehelm.sse.heartbeat-millis=100",
                "statehelm.sse.max-subscribers-per-arn=2",
                "statehelm.sse.max-global-subscribers=3"
        })
class ExecutionEventsSseControllerTest {

    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        PG.start();
    }

    @TestConfiguration
    static class DbConfig {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        }
    }

    private static final String SM_ARN = "arn:aws:states:us-east-1:123456789012:stateMachine:Flow";
    private static final String ARN = "arn:aws:states:us-east-1:123456789012:execution:Flow:run-1";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ExecutionStore store;
    @Autowired ExecutionEventsSseController controller;
    @Autowired ApplicationContext context;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<Sse> open = new ArrayList<>();

    @BeforeEach
    void seed() {
        jdbc.sql("TRUNCATE executions, state_machine_revisions, state_machines CASCADE").update();
        jdbc.sql("INSERT INTO state_machines (arn, name, definition_json, role_arn) "
                + "VALUES (:arn, 'Flow', '{}'::jsonb, 'arn:aws:iam::123456789012:role/r')").param("arn", SM_ARN).update();
        jdbc.sql("INSERT INTO state_machine_revisions (state_machine_arn, definition_json) VALUES (:arn, '{}'::jsonb)")
                .param("arn", SM_ARN).update();
        jdbc.sql("INSERT INTO executions (arn, state_machine_arn, revision_id, name, input_json) "
                + "SELECT :arn, :sm, revision_id, 'run-1', '{}'::jsonb FROM state_machine_revisions")
                .param("arn", ARN).param("sm", SM_ARN).update();
    }

    @AfterEach
    void closeStreams() {
        open.forEach(Sse::close);
    }

    @Test
    void replaysHistoryThenStreamsLiveEventsThenEnds() throws Exception {
        addEvent(1, "ExecutionStarted");
        addEvent(2, "PassStateEntered");
        Sse sse = connect(ARN, null);

        assertThat(sse.status).isEqualTo(200);
        assertThat(sse.next().event).isEqualTo("connected");
        Message first = sse.next();
        Message second = sse.next();
        assertThat(first.id).isEqualTo("1");
        assertThat(first.event).isEqualTo("ExecutionStarted");
        assertThat(second.id).isEqualTo("2");

        // Same JSON as GetExecutionHistory for the same event.
        JsonNode history = store.history(MAPPER.readTree("{\"executionArn\":\"" + ARN + "\"}"));
        assertThat(MAPPER.readTree(second.data)).isEqualTo(history.get("events").get(1));

        addEvent(3, "PassStateExited");
        Message live = sse.next();
        assertThat(live.id).isEqualTo("3");
        assertThat(live.event).isEqualTo("PassStateExited");

        finish("SUCCEEDED", "{\"ok\":true}");
        Message end = sse.next();
        assertThat(end.event).isEqualTo("end");
        JsonNode endBody = MAPPER.readTree(end.data);
        assertThat(endBody.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(endBody.get("output").asText()).isEqualTo("{\"ok\": true}");
        assertThat(sse.awaitClosed()).isTrue();
    }

    @Test
    void streamNamesTheFailedStateThatAwsEventsLeaveOut() throws Exception {
        jdbc.sql("INSERT INTO execution_events (execution_arn, event_id, previous_event_id, type, details_json) VALUES "
                + "(:arn, 1, 0, 'TaskFailed', '{\"name\":\"Boom\",\"error\":\"E\"}'), "
                + "(:arn, 2, 1, 'ParallelFailed', '{\"name\":\"Fan\",\"error\":\"E\"}')").param("arn", ARN).update();
        finish("FAILED", null);
        Sse sse = connect(ARN, null);
        assertThat(sse.next().event).isEqualTo("connected");

        JsonNode task = MAPPER.readTree(sse.next().data);
        assertThat(task.get("stateName").asText()).isEqualTo("Boom");
        assertThat(task.get("taskFailedEventDetails").has("name")).isFalse();
        Message parallel = sse.next();
        assertThat(parallel.event).isEqualTo("ParallelStateFailed");
        assertThat(MAPPER.readTree(parallel.data).get("stateName").asText()).isEqualTo("Fan");

        JsonNode history = store.history(MAPPER.readTree("{\"executionArn\":\"" + ARN + "\"}"));
        assertThat(history.findValue("stateName")).isNull();
    }

    @Test
    void resumesAfterLastEventIdHeaderAndAfterQueryParameter() throws Exception {
        for (int i = 1; i <= 4; i++) {
            addEvent(i, "PassStateEntered");
        }
        finish("SUCCEEDED", "1");

        Sse byHeader = connect(ARN, "2");
        assertThat(byHeader.next().event).isEqualTo("connected");
        assertThat(byHeader.next().id).isEqualTo("3");
        assertThat(byHeader.next().id).isEqualTo("4");
        assertThat(byHeader.next().event).isEqualTo("end");

        Sse byQuery = connect(ARN + "?after=3", null);
        assertThat(byQuery.next().event).isEqualTo("connected");
        assertThat(byQuery.next().id).isEqualTo("4");
        assertThat(byQuery.next().event).isEqualTo("end");
    }

    @Test
    void headerTakesPrecedenceOverQueryParameter() throws Exception {
        for (int i = 1; i <= 3; i++) {
            addEvent(i, "PassStateEntered");
        }
        finish("FAILED", null);
        Sse sse = connect(ARN + "?after=0", "2");
        assertThat(sse.next().event).isEqualTo("connected");
        Message only = sse.next();
        assertThat(only.id).isEqualTo("3");
        Message end = sse.next();
        assertThat(MAPPER.readTree(end.data).get("status").asText()).isEqualTo("FAILED");
    }

    @Test
    void replayBurstLargerThanOnePageArrivesCompleteAndInOrder() throws Exception {
        jdbc.sql("INSERT INTO execution_events (execution_arn, event_id, previous_event_id, type) "
                + "SELECT :arn, g, g - 1, 'PassStateEntered' FROM generate_series(1, 1200) g")
                .param("arn", ARN).update();
        finish("SUCCEEDED", "1");
        Sse sse = connect(ARN, null);
        assertThat(sse.next().event).isEqualTo("connected");
        for (int i = 1; i <= 1200; i++) {
            assertThat(sse.next().id).isEqualTo(String.valueOf(i));
        }
        assertThat(sse.next().event).isEqualTo("end");
    }

    @Test
    void unknownExecutionIsAJson404NotAStream() throws Exception {
        String missing = "arn:aws:states:us-east-1:123456789012:execution:Flow:nope";
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url(missing))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).doesNotContain("event-stream");
        assertThat(MAPPER.readTree(response.body()).toString()).contains("ExecutionDoesNotExist");
        assertThat(controller.totalActiveSubscribers()).isZero();
    }

    @Test
    void invalidArnIsRejectedWith400() {
        assertThatThrownBy(() -> ExecutionEventsSseController.validateExecutionArn("not-an-arn"))
                .isInstanceOf(AwsStepFunctionsException.class)
                .satisfies(ex -> assertThat(((AwsStepFunctionsException) ex).getHttpStatus()).isEqualTo(400));
    }

    @Test
    void subscriberCapsReturn429AndReleaseOnCompletion() throws Exception {
        Sse a = connect(ARN, null);
        Sse b = connect(ARN, null);
        assertThat(a.next().event).isEqualTo("connected");
        assertThat(b.next().event).isEqualTo("connected");
        assertThat(controller.activeSubscriberCount(ARN)).isEqualTo(2);

        HttpResponse<String> third = http.send(HttpRequest.newBuilder(URI.create(url(ARN))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(third.statusCode()).isEqualTo(429);
        assertThat(third.body()).contains("TooManyRequestsException");

        finish("SUCCEEDED", "1");
        assertThat(a.awaitClosed()).isTrue();
        assertThat(b.awaitClosed()).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> controller.totalActiveSubscribers() == 0);
    }

    @Test
    void clientDisconnectFreesTheSlotEvenWhenIdle() throws Exception {
        Sse sse = connect(ARN, null);
        assertThat(sse.next().event).isEqualTo("connected");
        assertThat(controller.activeSubscriberCount(ARN)).isEqualTo(1);

        sse.close();
        await().atMost(Duration.ofSeconds(10)).until(() -> controller.activeSubscriberCount(ARN) == 0);
        assertThat(controller.totalActiveSubscribers()).isZero();
    }

    @Test
    void shutdownDisconnectsStreamsWithoutAnEndEventSoClientsResumeElsewhere() throws Exception {
        // A separate controller, because shutting down is final and the injected one is shared.
        ExecutionEventsSseController stopping = new ExecutionEventsSseController(
                context.getBeanProvider(ExecutionStore.class), 2, 3, 60_000, 40, 100);
        stopping.streamExecutionEvents(ARN, null, null);
        assertThat(stopping.totalActiveSubscribers()).isEqualTo(1);

        stopping.disconnectStreams();
        assertThat(stopping.totalActiveSubscribers()).isZero();

        // A request that was already past the connector when shutdown began must not linger either.
        stopping.streamExecutionEvents(ARN, null, null);
        assertThat(stopping.totalActiveSubscribers()).isZero();
    }

    // ---- helpers ----

    private void addEvent(int id, String type) {
        jdbc.sql("INSERT INTO execution_events (execution_arn, event_id, previous_event_id, type, details_json) "
                        + "VALUES (:arn, :id, :prev, :type, '{\"n\":1}'::jsonb)")
                .param("arn", ARN).param("id", id).param("prev", id - 1).param("type", type).update();
    }

    private void finish(String status, String output) {
        jdbc.sql("UPDATE executions SET status = :s, output_json = CAST(:o AS jsonb), stopped_at = NOW() "
                + "WHERE arn = :arn").param("s", status).param("o", output).param("arn", ARN).update();
    }

    private String url(String arnAndQuery) {
        return "http://localhost:" + port + "/api/executions/"
                + (arnAndQuery.contains("?") ? arnAndQuery.replace("?", "/events?") : arnAndQuery + "/events");
    }

    private Sse connect(String arnAndQuery, String lastEventId) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url(arnAndQuery))).GET()
                .header("Accept", "text/event-stream");
        if (lastEventId != null) {
            req.header("Last-Event-ID", lastEventId);
        }
        HttpResponse<InputStream> response = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        Sse sse = new Sse(response);
        open.add(sse);
        return sse;
    }

    record Message(String id, String event, String data) {
    }

    /** Parses an SSE response body on a background thread into messages. */
    static final class Sse {
        private static final Message EOF = new Message(null, "<eof>", null);
        final int status;
        private final InputStream body;
        private final BlockingQueue<Message> queue = new LinkedBlockingQueue<>();

        Sse(HttpResponse<InputStream> response) {
            this.status = response.statusCode();
            this.body = response.body();
            Thread.ofVirtual().start(this::readLoop);
        }

        private void readLoop() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                String id = null;
                String event = null;
                StringBuilder data = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (event != null || data.length() > 0) {
                            queue.add(new Message(id, event, data.toString()));
                        }
                        id = null;
                        event = null;
                        data.setLength(0);
                    } else if (line.startsWith("id:")) {
                        id = line.substring(3).trim();
                    } else if (line.startsWith("event:")) {
                        event = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        data.append(line.substring(5));
                    }
                }
            } catch (IOException ignored) {
                // closed by the test
            } finally {
                queue.add(EOF);
            }
        }

        Message next() throws InterruptedException {
            Message m = queue.poll(10, TimeUnit.SECONDS);
            assertThat(m).as("an SSE message within 10 s").isNotNull();
            assertThat(m.event).as("stream still open").isNotEqualTo("<eof>");
            return m;
        }

        boolean awaitClosed() throws InterruptedException {
            while (true) {
                Message m = queue.poll(10, TimeUnit.SECONDS);
                if (m == null) {
                    return false;
                }
                if (m == EOF) {
                    return true;
                }
            }
        }

        void close() {
            try {
                body.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }
}
