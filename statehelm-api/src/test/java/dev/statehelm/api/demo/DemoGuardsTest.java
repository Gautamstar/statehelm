package dev.statehelm.api.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.api.AuthMode;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class DemoGuardsTest {

    private static final ObjectMapper M = new ObjectMapper();
    private final DemoProperties props = DemoProperties.defaultsEnabled();
    private final DemoDefinitionGuard defs = new DemoDefinitionGuard(props, M);

    @BeforeEach
    void clearContext() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static String machine(String states) {
        return "{\"StartAt\":\"A\",\"TimeoutSeconds\":60,\"States\":{" + states + "}}";
    }

    private void assertRejected(String definition, String fragment) {
        assertThatThrownBy(() -> defs.checkDefinition(definition))
                .isInstanceOfSatisfying(AwsStepFunctionsException.class, e -> {
                    assertThat(e.getErrorType()).isEqualTo("InvalidDefinition");
                    assertThat(e.getHttpStatus()).isEqualTo(400);
                    assertThat(e.getMessage()).contains(fragment);
                });
    }

    // ---- definition caps -----------------------------------------------------------------------

    @Test
    void acceptsAWellFormedSmallDefinition() {
        defs.checkDefinition(machine("\"A\":{\"Type\":\"Wait\",\"Seconds\":60,\"End\":true}"));
    }

    @Test
    void rejectsDefinitionOver32Kb() {
        assertRejected("{\"Comment\":\"" + "x".repeat(32_800) + "\",\"StartAt\":\"A\",\"TimeoutSeconds\":1,\"States\":{}}",
                "32768");
    }

    @Test
    void countsNestedStatesAgainstTheCap() {
        StringBuilder inner = new StringBuilder();
        for (int i = 0; i < 25; i++) {
            inner.append("\"B").append(i).append("\":{\"Type\":\"Pass\",\"End\":true},");
        }
        inner.setLength(inner.length() - 1);
        String parallel = "\"A\":{\"Type\":\"Parallel\",\"End\":true,\"Branches\":[{\"StartAt\":\"B0\",\"States\":{"
                + inner + "}}]}";
        assertRejected(machine(parallel), "25 states");
    }

    @Test
    void rejectsMoreThanTenParallelBranchesAndMapItemsOverTwenty() {
        String branch = "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}";
        String eleven = String.join(",", Collections.nCopies(11, branch));
        assertRejected(machine("\"A\":{\"Type\":\"Parallel\",\"End\":true,\"Branches\":[" + eleven + "]}"),
                "10 Parallel branches");
        String items = IntStream.range(0, 21).mapToObj(String::valueOf)
                .collect(Collectors.joining(","));
        assertRejected(machine("\"A\":{\"Type\":\"Map\",\"End\":true,\"Items\":[" + items
                + "],\"ItemProcessor\":{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Pass\",\"End\":true}}}}"),
                "20 Map items");
    }

    @Test
    void rejectsDynamicWaitsAndLongWaitsAndFarTimestamps() {
        assertRejected(machine("\"A\":{\"Type\":\"Wait\",\"SecondsPath\":\"$.s\",\"End\":true}"), "SecondsPath");
        assertRejected(machine("\"A\":{\"Type\":\"Wait\",\"TimestampPath\":\"$.t\",\"End\":true}"), "TimestampPath");
        assertRejected(machine("\"A\":{\"Type\":\"Wait\",\"Seconds\":61,\"End\":true}"), "capped at 60");
        assertRejected(machine("\"A\":{\"Type\":\"Wait\",\"Timestamp\":\"2999-01-01T00:00:00Z\",\"End\":true}"),
                "seconds ahead");
    }

    @Test
    void rejectsLargeAndDynamicTimeouts() {
        assertRejected("{\"StartAt\":\"A\",\"TimeoutSeconds\":121,\"States\":{}}", "capped at 120");
        assertRejected(machine("\"A\":{\"Type\":\"Task\",\"Resource\":\"x\",\"TimeoutSeconds\":121,\"End\":true}"),
                "capped at 120");
        assertRejected(machine("\"A\":{\"Type\":\"Task\",\"Resource\":\"x\",\"TimeoutSecondsPath\":\"$.t\",\"End\":true}"),
                "TimeoutSecondsPath");
        assertRejected("{\"StartAt\":\"A\",\"States\":{}}", "top-level TimeoutSeconds");
    }

    @Test
    void capsRetryBackoff() {
        assertRejected(machine("\"A\":{\"Type\":\"Task\",\"Resource\":\"x\",\"End\":true,"
                + "\"Retry\":[{\"ErrorEquals\":[\"States.ALL\"],\"MaxAttempts\":11}]}"), "MaxAttempts");
    }

    // ---- input caps ----------------------------------------------------------------------------

    @Test
    void inputCapsApplyToBytesAndArrays() {
        defs.checkInput("{\"a\":[1,2,3]}");
        assertThatThrownBy(() -> defs.checkInput("{\"x\":\"" + "y".repeat(65_600) + "\"}"))
                .isInstanceOf(AwsStepFunctionsException.class).hasMessageContaining("65536");
        String long21 = IntStream.range(0, 21).mapToObj(String::valueOf)
                .collect(Collectors.joining(","));
        assertThatThrownBy(() -> defs.checkInput("{\"deep\":{\"list\":[" + long21 + "]}}"))
                .isInstanceOf(AwsStepFunctionsException.class).hasMessageContaining("20 array items");
    }

    // ---- rate limiter and client key ------------------------------------------------------------

    @Test
    void tokenBucketAllowsBudgetThenRefillsOverTime() {
        AtomicLong now = new AtomicLong();
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(3, now::get);
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isFalse();
        assertThat(limiter.tryAcquire("b")).as("separate key, separate bucket").isTrue();
        now.addAndGet(20_000_000_000L); // 20 s refills one token at 3/min
        assertThat(limiter.tryAcquire("a")).isTrue();
        assertThat(limiter.tryAcquire("a")).isFalse();
    }

    @Test
    void clientKeyUsesRemoteAddressUnlessCfHeaderIsTrusted() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("10.1.2.3");
        req.addHeader("CF-Connecting-IP", "198.51.100.9");
        assertThat(new DemoClientResolver(false).resolve(req)).isEqualTo("10.1.2.3");
        assertThat(new DemoClientResolver(true).resolve(req)).isEqualTo("198.51.100.9");
        MockHttpServletRequest bad = new MockHttpServletRequest();
        bad.setRemoteAddr("10.1.2.3");
        bad.addHeader("CF-Connecting-IP", "<script>");
        assertThat(new DemoClientResolver(true).resolve(bad)).as("malformed header falls back").isEqualTo("10.1.2.3");
        assertThat(new DemoClientResolver(true).resolve(req.getRemoteAddr() == null ? req : new MockHttpServletRequest()))
                .as("no header falls back").isEqualTo("127.0.0.1");
    }

    // ---- startup validation --------------------------------------------------------------------

    @Test
    void startupValidationRules() {
        DemoProperties on = props;
        DemoProperties onNoAnon = new DemoProperties(true, false, null, false, null, 10, 6, 20, 1, 1, 1, 1, 1, 1, 1, 1, 1);
        DemoProperties off = new DemoProperties(false, false, null, false, null, 10, 6, 20, 1, 1, 1, 1, 1, 1, 1, 1, 1);
        assertThatThrownBy(() -> DemoStartupValidator.validate(on, AuthMode.SIGV4, true, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("allow-private-addresses");
        assertThatThrownBy(() -> DemoStartupValidator.validate(onNoAnon, AuthMode.DEV_BYPASS, false, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("allow-anonymous");
        assertThatThrownBy(() -> DemoStartupValidator.validate(on, AuthMode.SIGV4, false, true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("sqs");
        DemoStartupValidator.validate(on, AuthMode.DEV_BYPASS, false, false);
        DemoStartupValidator.validate(onNoAnon, AuthMode.SIGV4, false, false);
        DemoStartupValidator.validate(off, AuthMode.DEV_BYPASS, true, true); // disabled: nothing is checked
    }

    // ---- RPC guard -----------------------------------------------------------------------------

    private SfnRpcHandler stub() {
        SfnRpcHandler h = mock(SfnRpcHandler.class);
        when(h.handle(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            SfnAction a = inv.getArgument(0);
            return a == SfnAction.START_EXECUTION ? M.createObjectNode().put("executionArn", "arn:exec:" + System.nanoTime())
                    : M.createObjectNode();
        });
        return h;
    }

    private void asClient(String ip) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(DemoClientResolver.CLIENT_ATTRIBUTE, ip);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private JsonNode json(String s) throws Exception {
        return M.readTree(s);
    }

    @Test
    void seededMachinesAreProtectedFromUpdateAndDelete() throws Exception {
        SfnRpcHandler delegate = stub();
        DemoRpcGuard guard = new DemoRpcGuard(delegate, props, defs, mock(DemoRunningCounter.class));
        String arn = "arn:aws:states:us-east-1:123456789012:stateMachine:demo-choice";
        for (SfnAction a : new SfnAction[] {SfnAction.UPDATE_STATE_MACHINE, SfnAction.DELETE_STATE_MACHINE}) {
            assertThatThrownBy(() -> guard.handle(a, M.createObjectNode().put("stateMachineArn", arn)))
                    .isInstanceOfSatisfying(AwsStepFunctionsException.class,
                            e -> assertThat(e.getErrorType()).isEqualTo("AccessDeniedException"));
        }
        verify(delegate, never()).handle(org.mockito.ArgumentMatchers.eq(SfnAction.DELETE_STATE_MACHINE),
                org.mockito.ArgumentMatchers.any());
        guard.handle(SfnAction.DELETE_STATE_MACHINE, M.createObjectNode()
                .put("stateMachineArn", "arn:aws:states:us-east-1:123456789012:stateMachine:mine"));
    }

    @Test
    void startsAreRateLimitedPerClientAndPassThroughOtherwise() throws Exception {
        DemoRunningCounter counter = mock(DemoRunningCounter.class);
        DemoRpcGuard guard = new DemoRpcGuard(stub(), props, defs, counter);
        JsonNode body = json("{\"stateMachineArn\":\"a\",\"input\":\"{}\"}");
        asClient("1.1.1.1");
        for (int i = 0; i < props.startsPerMinute(); i++) {
            guard.handle(SfnAction.START_EXECUTION, body);
        }
        assertThatThrownBy(() -> guard.handle(SfnAction.START_EXECUTION, body))
                .isInstanceOfSatisfying(AwsStepFunctionsException.class, e -> {
                    assertThat(e.getErrorType()).isEqualTo("ThrottlingException");
                    assertThat(e.getHttpStatus()).isEqualTo(400);
                });
        asClient("2.2.2.2");
        guard.handle(SfnAction.START_EXECUTION, body);
        verify(counter, org.mockito.Mockito.atLeastOnce()).record(anyString(), org.mockito.ArgumentMatchers.eq("2.2.2.2"));
    }

    @Test
    void createsAreRateLimitedAndDefinitionsChecked() throws Exception {
        DemoRpcGuard guard = new DemoRpcGuard(stub(), props, defs, mock(DemoRunningCounter.class));
        asClient("3.3.3.3");
        String ok = M.writeValueAsString(M.createObjectNode().put("name", "n")
                .put("definition", machine("\"A\":{\"Type\":\"Succeed\"}")));
        for (int i = 0; i < props.createsPerMinute(); i++) {
            guard.handle(SfnAction.CREATE_STATE_MACHINE, json(ok));
        }
        assertThatThrownBy(() -> guard.handle(SfnAction.CREATE_STATE_MACHINE, json(ok)))
                .isInstanceOfSatisfying(AwsStepFunctionsException.class,
                        e -> assertThat(e.getErrorType()).isEqualTo("ThrottlingException"));
        asClient("4.4.4.4");
        String bad = M.writeValueAsString(M.createObjectNode().put("name", "n")
                .put("definition", "{\"StartAt\":\"A\",\"TimeoutSeconds\":999,\"States\":{}}"));
        assertThatThrownBy(() -> guard.handle(SfnAction.CREATE_STATE_MACHINE, json(bad)))
                .isInstanceOfSatisfying(AwsStepFunctionsException.class,
                        e -> assertThat(e.getErrorType()).isEqualTo("InvalidDefinition"));
    }

    @Test
    void runningCapsThrottleAndDoNotStart() throws Exception {
        DemoRunningCounter counter = mock(DemoRunningCounter.class);
        SfnRpcHandler delegate = stub();
        DemoRpcGuard guard = new DemoRpcGuard(delegate, props, defs, counter);
        JsonNode body = json("{\"stateMachineArn\":\"a\"}");
        asClient("5.5.5.5");
        when(counter.runningTotal()).thenReturn(50);
        assertThatThrownBy(() -> guard.handle(SfnAction.START_EXECUTION, body))
                .hasMessageContaining("global");
        when(counter.runningTotal()).thenReturn(1);
        when(counter.runningFor("5.5.5.5")).thenReturn(5);
        assertThatThrownBy(() -> guard.handle(SfnAction.START_EXECUTION, body))
                .hasMessageContaining("per client");
        verify(delegate, never()).handle(org.mockito.ArgumentMatchers.eq(SfnAction.START_EXECUTION),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void readOnlyActionsAreUntouched() {
        SfnRpcHandler delegate = stub();
        DemoRpcGuard guard = new DemoRpcGuard(delegate, props, defs, mock(DemoRunningCounter.class));
        guard.handle(SfnAction.LIST_STATE_MACHINES, M.createObjectNode());
        verify(delegate).handle(org.mockito.ArgumentMatchers.eq(SfnAction.LIST_STATE_MACHINES),
                org.mockito.ArgumentMatchers.any());
    }
}
