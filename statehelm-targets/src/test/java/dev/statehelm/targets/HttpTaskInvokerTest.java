package dev.statehelm.targets;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpTaskInvokerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private HttpTaskInvoker localhostInvoker;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        localhostInvoker = new HttpTaskInvoker(new SsrfGuard(true));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void runsManyCallsToOneHostAtTheSameTime() {
        int calls = 40;
        CountDownLatch allArrived = new CountDownLatch(calls);
        server.createContext(
                "/together",
                exchange -> {
                    allArrived.countDown();
                    try {
                        // Nobody gets an answer until every call is here, so any queueing times out.
                        allArrived.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.sendResponseHeaders(200, 2);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write("{}".getBytes(StandardCharsets.UTF_8));
                    }
                });
        InvocationRequest request =
                new InvocationRequest(
                        "arn:exec:1", "CallApi", baseUrl + "/together", "{}", null, Duration.ofSeconds(3));

        List<CompletableFuture<InvocationResult>> results =
                IntStream.range(0, calls)
                        .mapToObj(
                                i ->
                                        CompletableFuture.supplyAsync(
                                                () -> localhostInvoker.invoke(request), Thread::startVirtualThread))
                        .toList();

        assertThat(results)
                .extracting(CompletableFuture::join)
                .containsOnly(new InvocationResult.Success("{}"));
    }

    @Test
    void returnsSuccessOn2xxJsonResponse() {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedMethod = new AtomicReference<>();
        server.createContext(
                "/ok",
                exchange -> {
                    receivedMethod.set(exchange.getRequestMethod());
                    receivedBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    byte[] resp = "{\"result\":42}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                });

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "CallApi",
                                baseUrl + "/ok",
                                "{\"input\":\"hello\"}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isEqualTo(new InvocationResult.Success("{\"result\":42}"));
        assertThat(receivedMethod.get()).isEqualTo("POST");
        assertThat(receivedBody.get()).isEqualTo("{\"input\":\"hello\"}");
    }

    @Test
    void returnsEmptyJsonObjectOn204NoContent() {
        server.createContext(
                "/empty",
                exchange -> {
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                });

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "Notify",
                                baseUrl + "/empty",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isEqualTo(new InvocationResult.Success("{}"));
    }

    @Test
    void mapsNon2xxToStatesTaskFailed() {
        server.createContext(
                "/fail",
                exchange -> {
                    byte[] resp = "{\"error\":\"bad\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(502, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                });

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "FailApi",
                                baseUrl + "/fail",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        InvocationResult.Failure failure = (InvocationResult.Failure) result;
        assertThat(failure.error()).isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
        assertThat(failure.cause()).contains("502");
    }

    @Test
    void mapsTimeoutToStatesTimeout() {
        server.createContext(
                "/slow",
                exchange -> {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    byte[] resp = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                });

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "SlowApi",
                                baseUrl + "/slow",
                                "{}",
                                null,
                                Duration.ofMillis(120)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        InvocationResult.Failure failure = (InvocationResult.Failure) result;
        assertThat(failure.error()).isEqualTo(HttpTaskInvoker.ERROR_TIMEOUT);
    }

    @Test
    void enforcesResponseSizeCap() {
        server.createContext(
                "/large",
                exchange -> {
                    byte[] resp = ("\"" + "x".repeat(200) + "\"").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                });

        HttpTaskInvoker smallCapInvoker = new HttpTaskInvoker(new SsrfGuard(true), 64);
        InvocationResult result =
                smallCapInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "LargeApi",
                                baseUrl + "/large",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        InvocationResult.Failure failure = (InvocationResult.Failure) result;
        assertThat(failure.error()).isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
        assertThat(failure.cause()).contains("64");
    }

    @Test
    void rejectsUnsupportedSchemes() {
        InvocationResult fileResult =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "ReadFile",
                                "file:///etc/passwd",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));
        InvocationResult ftpResult =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "FtpCall",
                                "ftp://example.com/resource",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(fileResult).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) fileResult).error())
                .isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
        assertThat(ftpResult).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) ftpResult).error())
                .isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
    }

    @Test
    void strictSsrfGuardBlocksLocalhostBeforeConnecting() {
        AtomicBoolean serverHit = new AtomicBoolean(false);
        server.createContext(
                "/blocked",
                exchange -> {
                    serverHit.set(true);
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                });

        HttpTaskInvoker strictInvoker = new HttpTaskInvoker(new SsrfGuard());
        InvocationResult result =
                strictInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "LocalTask",
                                baseUrl + "/blocked",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) result).error())
                .isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
        assertThat(serverHit.get()).isFalse();
    }

    @Test
    void doesNotFollowRedirects() {
        AtomicBoolean secretHit = new AtomicBoolean(false);
        server.createContext(
                "/secret",
                exchange -> {
                    secretHit.set(true);
                    byte[] resp = "{\"secret\":true}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                });
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", baseUrl + "/secret");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "RedirectTask",
                                baseUrl + "/redirect",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) result).cause()).contains("302");
        assertThat(secretHit.get()).isFalse();
    }

    @Test
    void sendsTaskTokenInHeaderAndBodyAndReturnsWaitingForToken() throws Exception {
        AtomicReference<String> tokenHeader = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        server.createContext(
                "/callback",
                exchange -> {
                    tokenHeader.set(
                            exchange.getRequestHeaders()
                                    .getFirst(HttpTaskInvoker.TASK_TOKEN_HEADER));
                    receivedBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    byte[] resp = "{\"accepted\":true}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(202, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                });

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "WaitTask",
                                baseUrl + "/callback",
                                "{\"orderId\":99}",
                                "tok-abc-123",
                                Duration.ofSeconds(5)));

        assertThat(result).isEqualTo(new InvocationResult.WaitingForToken());
        assertThat(tokenHeader.get()).isEqualTo("tok-abc-123");
        JsonNode json = MAPPER.readTree(receivedBody.get());
        assertThat(json.get("orderId").asInt()).isEqualTo(99);
        assertThat(json.get("taskToken").asText()).isEqualTo("tok-abc-123");
    }

    @Test
    void mapsConnectionRefusedToStatesTaskFailed() throws IOException {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "ClosedPort",
                                "http://127.0.0.1:" + unusedPort + "/nope",
                                "{}",
                                null,
                                Duration.ofSeconds(2)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) result).error())
                .isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
    }

    @Test
    void dnsRebindingToLoopbackIsBlockedAtConnectTimeWithoutConnecting() {
        AtomicBoolean serverHit = new AtomicBoolean(false);
        server.createContext(
                "/rebind",
                exchange -> {
                    serverHit.set(true);
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                });
        AtomicInteger lookups = new AtomicInteger();
        SsrfGuard rebindingGuard =
                new SsrfGuard(
                        false,
                        host ->
                                new InetAddress[] {
                                    lookups.getAndIncrement() == 0
                                            ? InetAddress.getByAddress(
                                                    host, new byte[] {8, 8, 8, 8})
                                            : InetAddress.getByAddress(
                                                    host, new byte[] {127, 0, 0, 1})
                                });

        InvocationResult result =
                new HttpTaskInvoker(rebindingGuard)
                        .invoke(
                                new InvocationRequest(
                                        "arn:exec:1",
                                        "Rebind",
                                        "http://rebind.example:" + server.getAddress().getPort()
                                                + "/rebind",
                                        "{}",
                                        null,
                                        Duration.ofSeconds(5)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) result).cause()).contains("Blocked");
        assertThat(lookups.get()).isGreaterThanOrEqualTo(2);
        assertThat(serverHit.get()).isFalse();
    }

    @Test
    void redirectToPrivateAddressIsNotFollowed() {
        AtomicBoolean privateHit = new AtomicBoolean(false);
        server.createContext(
                "/private",
                exchange -> {
                    privateHit.set(true);
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                });
        server.createContext(
                "/redir",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/private");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });

        InvocationResult result =
                localhostInvoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "Redir",
                                baseUrl + "/redir",
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        assertThat(privateHit.get()).isFalse();
    }
}
