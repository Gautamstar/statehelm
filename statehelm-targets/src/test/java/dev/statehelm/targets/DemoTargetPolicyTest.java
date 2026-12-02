package dev.statehelm.targets;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Proves the demo-mode HTTP target allowlist and the narrow loopback exception. */
class DemoTargetPolicyTest {

    private HttpServer server;
    private int port;
    private final AtomicInteger dnsLookups = new AtomicInteger();
    private final AtomicInteger adminHits = new AtomicInteger();
    private HttpTaskInvoker invoker;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/demo/echo", ex -> reply(ex, 200, "{\"echo\":true}", null));
        server.createContext("/demo/redirect", ex ->
                reply(ex, 302, "", "http://127.0.0.1:" + port + "/admin"));
        server.createContext("/admin", ex -> {
            adminHits.incrementAndGet();
            reply(ex, 200, "{\"admin\":true}", null);
        });
        server.start();
        port = server.getAddress().getPort();
        SsrfGuard strict = new SsrfGuard(false, host -> {
            dnsLookups.incrementAndGet();
            return new InetAddress[] {InetAddress.getByAddress(new byte[] {127, 0, 0, 1})};
        });
        DemoTargetPolicy policy = new DemoTargetPolicy(() -> port, Set.of("rebind.example.test"));
        invoker = new HttpTaskInvoker(strict, 4096, new ObjectMapper(), policy);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int code, String body, String location)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (location != null) {
            ex.getResponseHeaders().add("Location", location);
        }
        ex.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            ex.getResponseBody().write(bytes);
        }
        ex.close();
    }

    private InvocationResult call(String url) {
        return invoker.invoke(new InvocationRequest("arn:e", "S", url, "{}", null, Duration.ofSeconds(5)));
    }

    private void assertDeniedBeforeDns(String url) {
        InvocationResult r = call(url);
        assertThat(r).isInstanceOf(InvocationResult.Failure.class);
        InvocationResult.Failure f = (InvocationResult.Failure) r;
        assertThat(f.error()).isEqualTo("States.TaskFailed");
        assertThat(f.cause()).isEqualTo("target not allowed in demo mode");
        assertThat(dnsLookups.get()).as("no DNS lookup before the allowlist decision").isZero();
    }

    @Test
    void ownEndpointOnExactHostPortAndPathIsReachedThroughInvoker() {
        InvocationResult r = call("http://127.0.0.1:" + port + "/demo/echo");
        assertThat(r).isInstanceOf(InvocationResult.Success.class);
        assertThat(dnsLookups.get()).isZero();
    }

    @Test
    void normalizedPathStillInsideDemoPrefixIsAllowed() {
        assertThat(call("http://127.0.0.1:" + port + "/demo/./echo")).isInstanceOf(InvocationResult.Success.class);
    }

    @Test
    void loopbackOnOtherPortIsDenied() {
        assertDeniedBeforeDns("http://127.0.0.1:" + (port + 1) + "/demo/echo");
        assertDeniedBeforeDns("http://127.0.0.1/demo/echo");
    }

    @Test
    void loopbackOnOtherPathsIsDenied() {
        assertDeniedBeforeDns("http://127.0.0.1:" + port + "/admin");
        assertDeniedBeforeDns("http://127.0.0.1:" + port + "/demo");
        assertDeniedBeforeDns("http://127.0.0.1:" + port + "/demox/echo");
        assertDeniedBeforeDns("http://127.0.0.1:" + port + "/demo/../admin");
        assertDeniedBeforeDns("http://127.0.0.1:" + port + "/demo/%2e%2e/admin");
        assertDeniedBeforeDns("http://127.0.0.1:" + port + "/demo/..%2fadmin");
        assertDeniedBeforeDns("http://127.0.0.1:" + port + "/actuator/prometheus");
        assertThat(adminHits.get()).isZero();
    }

    @Test
    void localhostAliasesAndOtherLoopbackFormsAreDenied() {
        assertDeniedBeforeDns("http://localhost:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://LOCALHOST.:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://127.0.0.2:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://127.1:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://2130706433:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://0.0.0.0:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://user@127.0.0.1:" + port + "/demo/echo");
        assertDeniedBeforeDns("https://127.0.0.1:" + port + "/demo/echo");
    }

    @Test
    void ipv6LoopbackIsDenied() {
        assertDeniedBeforeDns("http://[::1]:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://[::ffff:127.0.0.1]:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://[0:0:0:0:0:0:0:1]:" + port + "/demo/echo");
    }

    @Test
    void cloudMetadataAndPrivateAddressesAreDenied() {
        assertDeniedBeforeDns("http://169.254.169.254/latest/meta-data/");
        assertDeniedBeforeDns("http://169.254.169.254:" + port + "/demo/echo");
        assertDeniedBeforeDns("http://10.0.0.1/demo/echo");
    }

    @Test
    void dnsNameResolvingToLoopbackIsDeniedBeforeAnyLookup() {
        assertDeniedBeforeDns("http://rebinds-to-loopback.example.test:" + port + "/demo/echo");
    }

    @Test
    void allowlistedHostResolvingToLoopbackIsStillBlockedByTheSsrfGuard() {
        InvocationResult r = call("http://rebind.example.test:" + port + "/demo/echo");
        assertThat(r).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) r).cause()).contains("Blocked");
        assertThat(dnsLookups.get()).isEqualTo(1);
    }

    @Test
    void redirectsFromOwnEndpointAreNotFollowed() {
        InvocationResult r = call("http://127.0.0.1:" + port + "/demo/redirect");
        assertThat(r).isInstanceOf(InvocationResult.Failure.class);
        assertThat(adminHits.get()).isZero();
    }

    @Test
    void sqsAndNonHttpSchemesAreDenied() {
        assertThat(call("file:///etc/passwd")).isInstanceOf(InvocationResult.Failure.class);
        assertThat(call("gopher://127.0.0.1:" + port + "/demo/echo")).isInstanceOf(InvocationResult.Failure.class);
    }

    @Test
    void policyDecisionsAreExact() {
        DemoTargetPolicy p = new DemoTargetPolicy(() -> 8080, Set.of("Api.Example.com", "x.example.com:8443"));
        assertThat(p.evaluate(URI.create("http://127.0.0.1:8080/demo/fail")))
                .isEqualTo(DemoTargetPolicy.Decision.SELF_LOOPBACK);
        assertThat(p.evaluate(URI.create("https://api.example.com/path")))
                .isEqualTo(DemoTargetPolicy.Decision.ALLOWLISTED_HOST);
        assertThat(p.evaluate(URI.create("https://x.example.com:8443/p")))
                .isEqualTo(DemoTargetPolicy.Decision.ALLOWLISTED_HOST);
        assertThat(p.evaluate(URI.create("https://x.example.com/p"))).isEqualTo(DemoTargetPolicy.Decision.DENY);
        assertThat(p.evaluate(URI.create("https://sub.api.example.com/p"))).isEqualTo(DemoTargetPolicy.Decision.DENY);
        assertThat(new DemoTargetPolicy(() -> 0, Set.of())
                .evaluate(URI.create("http://127.0.0.1:0/demo/echo"))).isEqualTo(DemoTargetPolicy.Decision.DENY);
    }
}
