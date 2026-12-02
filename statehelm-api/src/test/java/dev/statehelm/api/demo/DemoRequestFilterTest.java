package dev.statehelm.api.demo;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.api.ExecutionCommands;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DemoRequestFilterTest {

    private final CountDownLatch callbackDone = new CountDownLatch(1);
    private final AtomicReference<String> callbackToken = new AtomicReference<>();
    private final AtomicReference<String> callbackOutput = new AtomicReference<>();

    private final ExecutionCommands commands = new ExecutionCommands() {
        public Started startExecution(StartRequest r) { return new Started("a", Instant.now()); }
        public SyncResult startSyncExecution(StartRequest r) { return null; }
        public Instant stopExecution(String a, String e, String c) { return Instant.now(); }
        public void sendTaskSuccess(String token, String out) {
            callbackToken.set(token);
            callbackOutput.set(out);
            callbackDone.countDown();
        }
        public void sendTaskFailure(String t, String e, String c) { }
        public void sendTaskHeartbeat(String t) { }
    };

    private final DemoProperties props = DemoProperties.defaultsEnabled();
    private final DemoRequestFilter filter = new DemoRequestFilter(new DemoClientResolver(false), props,
            new ObjectMapper(), () -> commands);

    private MockHttpServletResponse call(String method, String path, String remote, String... headers) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setRemoteAddr(remote);
        for (int i = 0; i < headers.length; i += 2) {
            req.addHeader(headers[i], headers[i + 1]);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    void echoFailAndDelayServeOnlyToLoopback() throws Exception {
        assertThat(call("GET", "/demo/echo", "127.0.0.1").getStatus()).isEqualTo(200);
        assertThat(call("POST", "/demo/fail", "127.0.0.1").getStatus()).isEqualTo(500);
        assertThat(call("GET", "/demo/delay/10", "127.0.0.1").getContentAsString()).contains("10");
        assertThat(call("GET", "/demo/echo", "203.0.113.5").getStatus()).isEqualTo(404);
    }

    @Test
    void delayIsCappedAtFiveSeconds() throws Exception {
        long t0 = System.nanoTime();
        MockHttpServletResponse res = call("GET", "/demo/delay/999999", "127.0.0.1");
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(res.getContentAsString()).contains("5000");
        assertThat(ms).isBetween(4900L, 8000L);
    }

    @Test
    void proxiedRequestsAndUnknownPathsAndMethodsAreRefused() throws Exception {
        assertThat(call("GET", "/demo/echo", "127.0.0.1", "CF-Connecting-IP", "1.2.3.4").getStatus()).isEqualTo(404);
        assertThat(call("GET", "/demo/echo", "127.0.0.1", "X-Forwarded-For", "1.2.3.4").getStatus()).isEqualTo(404);
        assertThat(call("GET", "/demo/other", "127.0.0.1").getStatus()).isEqualTo(404);
        assertThat(call("DELETE", "/demo/echo", "127.0.0.1").getStatus()).isEqualTo(404);
    }

    @Test
    void callbackTokenSendsTaskSuccessAfterAboutOneSecond() throws Exception {
        long t0 = System.nanoTime();
        MockHttpServletResponse res = call("POST", "/demo/callback-token", "127.0.0.1",
                "X-Statehelm-Task-Token", "tok-123");
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(callbackDone.getCount()).as("not yet called on return").isEqualTo(1);
        assertThat(callbackDone.await(5, TimeUnit.SECONDS)).isTrue();
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(ms).isGreaterThanOrEqualTo(950L);
        assertThat(callbackToken.get()).isEqualTo("tok-123");
        assertThat(callbackOutput.get()).contains("callback");
    }

    @Test
    void callbackTokenWithoutHeaderIsBadRequest() throws Exception {
        assertThat(call("POST", "/demo/callback-token", "127.0.0.1").getStatus()).isEqualTo(400);
    }

    @Test
    void sseConnectsAreThrottledAfterTheBudget() throws Exception {
        AtomicInteger passed = new AtomicInteger();
        AtomicBoolean throttled = new AtomicBoolean();
        for (int i = 0; i < props.sseConnectsPerMinute() + 1; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/executions/arn:x/events");
            req.setRemoteAddr("9.9.9.9");
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);
            if (res.getStatus() == 400 && res.getContentAsString().contains("ThrottlingException")) {
                throttled.set(true);
            } else if (chain.getRequest() != null) {
                passed.incrementAndGet();
            }
        }
        assertThat(passed.get()).isEqualTo(props.sseConnectsPerMinute());
        assertThat(throttled).isTrue();
    }

    @Test
    void otherPathsAreNotRateLimitedAsSse() throws Exception {
        for (int i = 0; i < 100; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/");
            req.setRemoteAddr("8.8.8.8");
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).isNotNull();
        }
    }
}
