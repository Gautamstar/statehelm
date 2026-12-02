package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.statehelm.targets.InvocationResult;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class JoinBarrierTest {

    private static String out(EngineHarness h, String arn) {
        return (String) h.execution(arn).get("output");
    }

    @Test
    void parallelRunsBranchesAndCollectsResultsInBranchOrder() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"P","States":{
                 "P":{"Type":"Parallel","ResultPath":"$.out","Next":"Done","Branches":[
                   {"StartAt":"A","States":{"A":{"Type":"Pass","Result":"a","End":true}}},
                   {"StartAt":"B1","States":{"B1":{"Type":"Pass","Result":"b1","Next":"B2"},"B2":{"Type":"Task","Resource":"https://x.test","End":true}}}]},
                 "Done":{"Type":"Succeed"}}}""")) {
            h.invoker.handler = r -> new InvocationResult.Success("\"b2\"");
            String arn = h.start("{\"in\":1}");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(Json.parse(out(h, arn))).isEqualTo(Json.parse("{\"in\":1,\"out\":[\"a\",\"b2\"]}"));
            assertThat(h.jdbc.sql("SELECT status, remaining_count FROM join_barriers").query().singleRow())
                    .containsEntry("status", "COMPLETED").containsEntry("remaining_count", 0);
        }
    }

    @Test
    void twoBranchesFinishingTogetherAdvanceTheParentExactlyOnce() throws Exception {
        int branches = 8;
        StringBuilder defs = new StringBuilder();
        for (int i = 0; i < branches; i++) {
            defs.append(i > 0 ? "," : "")
                    .append("{\"StartAt\":\"T\",\"States\":{\"T\":{\"Type\":\"Task\",\"Resource\":\"https://x.test\",\"End\":true}}}");
        }
        String def = "{\"StartAt\":\"P\",\"States\":{\"P\":{\"Type\":\"Parallel\",\"Next\":\"After\",\"Branches\":[" + defs
                + "]},\"After\":{\"Type\":\"Succeed\"}}}";
        for (int round = 0; round < 10; round++) {
            try (var h = new EngineHarness(def)) {
                CyclicBarrier together = new CyclicBarrier(branches);
                h.invoker.handler = r -> {
                    try {
                        together.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return new InvocationResult.Success("1");
                };
                String arn = h.start("{}");
                h.engine.runner().runOnce(); // runs the Parallel state, creating the branches
                assertThat(h.engine.runner().runOnce()).isEqualTo(branches); // all branches finish at the same moment
                assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs WHERE state_name = 'After'").query(Integer.class).single())
                        .as("parent advanced exactly once").isEqualTo(1);
                assertThat(h.eventTypes(arn).stream().filter(t -> t.equals("ParallelStateExited")).count()).isEqualTo(1);
                assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
                assertThat(Json.parse(out(h, arn))).isEqualTo(Json.parse("[1,1,1,1,1,1,1,1]"));
            }
        }
    }

    @Test
    void mapHonorsMaxConcurrencyAndKeepsItemOrder() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"M","States":{
                 "M":{"Type":"Map","ItemsPath":"$.items","MaxConcurrency":2,"ItemSelector":{"v.$":"$$.Map.Item.Value","base.$":"$.base"},
                      "ResultPath":"$.res","End":true,
                      "ItemProcessor":{"ProcessorConfig":{"Mode":"INLINE"},"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test","End":true}}}}}}""")) {
            AtomicInteger active = new AtomicInteger();
            AtomicInteger peak = new AtomicInteger();
            h.invoker.handler = r -> {
                int now = active.incrementAndGet();
                peak.accumulateAndGet(now, Math::max);
                try {
                    Thread.sleep(80);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                active.decrementAndGet();
                return new InvocationResult.Success(r.payloadJson());
            };
            String arn = h.start("{\"base\":\"b\",\"items\":[1,2,3,4,5]}");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(peak.get()).isEqualTo(2);
            assertThat(Json.parse(out(h, arn)).path("res")).isEqualTo(Json.parse(
                    "[{\"v\":1,\"base\":\"b\"},{\"v\":2,\"base\":\"b\"},{\"v\":3,\"base\":\"b\"},{\"v\":4,\"base\":\"b\"},{\"v\":5,\"base\":\"b\"}]"));
        }
    }

    @Test
    void emptyMapSucceedsImmediatelyWithAnEmptyArray() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"M","States":{
                 "M":{"Type":"Map","ItemsPath":"$.items","End":true,
                      "ItemProcessor":{"ProcessorConfig":{"Mode":"INLINE"},"StartAt":"P","States":{"P":{"Type":"Pass","End":true}}}}}}""")) {
            String arn = h.start("{\"items\":[]}");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(out(h, arn)).isEqualTo("[]");
        }
    }

    @Test
    void failedBranchCancelsSiblingsAndTheParallelCatchTakesOver() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"P","States":{
                 "P":{"Type":"Parallel","Next":"Ok","Catch":[{"ErrorEquals":["Boom"],"ResultPath":"$.err","Next":"Handled"}],"Branches":[
                   {"StartAt":"Bad","States":{"Bad":{"Type":"Fail","Error":"Boom","Cause":"c"}}},
                   {"StartAt":"W","States":{"W":{"Type":"Wait","Seconds":3600,"End":true}}}]},
                 "Ok":{"Type":"Succeed"},
                 "Handled":{"Type":"Pass","End":true}}}""")) {
            String arn = h.start("{}");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(Json.parse(out(h, arn)).path("err").path("Error").asText()).isEqualTo("Boom");
            assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs WHERE status <> 'DONE'").query(Integer.class).single()).isZero();
            assertThat(h.jdbc.sql("SELECT status FROM join_barriers").query(String.class).single()).isEqualTo("FAILED");
        }
    }

    @Test
    void uncaughtBranchFailureFailsTheExecutionAndParallelRetryRerunsBranches() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"P","States":{
                 "P":{"Type":"Parallel","End":true,"Retry":[{"ErrorEquals":["Flaky"],"IntervalSeconds":1,"MaxAttempts":1}],"Branches":[
                   {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://x.test","End":true}}}]}}}""")) {
            AtomicInteger calls = new AtomicInteger();
            h.invoker.handler = r -> new InvocationResult.Failure(calls.incrementAndGet() == 1 ? "Flaky" : "Hard", "x");
            String arn = h.start("{}");
            h.engine.runner().runOnce(); // parallel
            h.engine.runner().runOnce(); // branch fails with Flaky -> parent retries
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            h.jdbc.sql("UPDATE step_jobs SET available_at = NOW() WHERE status = 'PENDING'").update();
            assertThat(h.runToEnd(arn)).isEqualTo("FAILED");
            assertThat(h.execution(arn)).containsEntry("error", "Hard");
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    @Test
    void parallelNestedInMapKeepsItemContext() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"M","States":{
                 "M":{"Type":"Map","ItemsPath":"$.items","End":true,
                      "ItemProcessor":{"ProcessorConfig":{"Mode":"INLINE"},"StartAt":"P","States":{
                        "P":{"Type":"Parallel","End":true,"Branches":[
                          {"StartAt":"X","States":{"X":{"Type":"Pass","Parameters":{"i.$":"$$.Map.Item.Index"},"End":true}}},
                          {"StartAt":"Y","States":{"Y":{"Type":"Pass","Result":"y","End":true}}}]}}}}}}""")) {
            String arn = h.start("{\"items\":[\"a\",\"b\",\"c\"]}");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(Json.parse(out(h, arn))).isEqualTo(Json.parse(
                    "[[{\"i\":0},\"y\"],[{\"i\":1},\"y\"],[{\"i\":2},\"y\"]]"));
        }
    }
}
