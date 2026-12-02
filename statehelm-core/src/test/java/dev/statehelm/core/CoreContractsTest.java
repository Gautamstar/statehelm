package dev.statehelm.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.ComparisonOperator;
import dev.statehelm.core.asl.PassState;
import dev.statehelm.core.asl.PathSpec;
import dev.statehelm.core.asl.StateMachineDefinition;
import dev.statehelm.core.asl.SucceedState;
import dev.statehelm.core.error.AslValidationException;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CoreContractsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void pathSpecDistinguishesRootNullAndExpression() {
        assertThat(PathSpec.of("$")).isEqualTo(PathSpec.ROOT).satisfies(p -> {
            assertThat(p.isRoot()).isTrue();
            assertThat(p.isNull()).isFalse();
            assertThat(p.expression()).contains("$");
        });

        assertThat(PathSpec.of(null)).isEqualTo(PathSpec.NULL).satisfies(p -> {
            assertThat(p.isRoot()).isFalse();
            assertThat(p.isNull()).isTrue();
            assertThat(p.expression()).isEmpty();
        });

        assertThat(PathSpec.of("$.order.id")).isEqualTo(new PathSpec.Expression("$.order.id"))
                .satisfies(p -> assertThat(p.expression()).contains("$.order.id"));

        assertThatThrownBy(() -> PathSpec.of("   "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void comparisonOperatorsCoverAllAslKeys() {
        assertThat(ComparisonOperator.values()).hasSize(39);
        for (ComparisonOperator op : ComparisonOperator.values()) {
            assertThat(ComparisonOperator.fromAslKey(op.aslKey())).contains(op);
            assertThat(op.isPathOperator()).isEqualTo(op.aslKey().endsWith("Path"));
        }
        assertThat(ComparisonOperator.fromAslKey("UnknownOp")).isEmpty();
    }

    @Test
    void sfnActionParsesAllFourteenTargetHeaders() {
        assertThat(SfnAction.values()).hasSize(14);
        for (SfnAction action : SfnAction.values()) {
            assertThat(SfnAction.fromTargetHeader("AWSStepFunctions." + action.actionName()))
                    .contains(action);
        }
        assertThat(SfnAction.fromTargetHeader(null)).isEmpty();
        assertThat(SfnAction.fromTargetHeader("OtherService.CreateStateMachine")).isEmpty();
        assertThat(SfnAction.fromTargetHeader("AWSStepFunctions.NonExistent")).isEmpty();
    }

    @Test
    void aslContextSerializesExecutionStateAndMapItem() {
        Instant started = Instant.parse("2026-12-01T12:00:00Z");
        Instant entered = Instant.parse("2026-12-01T12:00:05Z");
        ObjectNode input = mapper.createObjectNode().put("orderId", "ord-42");

        AslContext ctx = AslContext.initial(
                        "arn:aws:states:us-east-1:123456789012:execution:OrderFlow:exec-1",
                        "exec-1",
                        input,
                        "arn:aws:iam::123456789012:role/StepRole",
                        started,
                        "arn:aws:states:us-east-1:123456789012:stateMachine:OrderFlow",
                        "OrderFlow",
                        "Init"
                )
                .withState("ProcessItem", entered)
                .withRetryCount(2)
                .withTaskToken("tok-abc")
                .withMapItem(3, mapper.getNodeFactory().textNode("item-3"));

        JsonNode json = ctx.toJsonNode(mapper);
        assertThat(json.at("/Execution/Id").asText())
                .isEqualTo("arn:aws:states:us-east-1:123456789012:execution:OrderFlow:exec-1");
        assertThat(json.at("/Execution/Input/orderId").asText()).isEqualTo("ord-42");
        assertThat(json.at("/Execution/Name").asText()).isEqualTo("exec-1");
        assertThat(json.at("/Execution/StartTime").asText()).isEqualTo("2026-12-01T12:00:00Z");
        assertThat(json.at("/State/Name").asText()).isEqualTo("ProcessItem");
        assertThat(json.at("/State/EnteredTime").asText()).isEqualTo("2026-12-01T12:00:05Z");
        assertThat(json.at("/State/RetryCount").asInt()).isEqualTo(2);
        assertThat(json.at("/StateMachine/Name").asText()).isEqualTo("OrderFlow");
        assertThat(json.at("/Task/Token").asText()).isEqualTo("tok-abc");
        assertThat(json.at("/Map/Item/Index").asInt()).isEqualTo(3);
        assertThat(json.at("/Map/Item/Value").asText()).isEqualTo("item-3");
    }

    @Test
    void stateMachineDefinitionDefensiveCopyAndErrors() {
        Map<String, dev.statehelm.core.asl.AslState> states = new LinkedHashMap<>();
        PassState start = new PassState("Start", null, null, null, null, null, null, "Done", false);
        SucceedState done = new SucceedState("Done", null, null, null);
        states.put("Start", start);
        states.put("Done", done);

        StateMachineDefinition def = new StateMachineDefinition("desc", "Start", "1.0", 60, states);
        states.clear();

        assertThat(def.states()).containsKeys("Start", "Done");
        assertThat(def.requireState("Start").isTerminal()).isFalse();
        assertThat(def.requireState("Done").isTerminal()).isTrue();
        assertThatThrownBy(() -> def.states().put("Extra", done))
                .isInstanceOf(UnsupportedOperationException.class);

        AslValidationException valEx = new AslValidationException(List.of("err1", "err2"));
        assertThat(valEx.getErrorType()).isEqualTo("InvalidDefinition");
        assertThat(valEx.getHttpStatus()).isEqualTo(400);
        assertThat(valEx.getMessage()).isEqualTo("err1; err2");

        AwsStepFunctionsException notImpl = AwsStepFunctionsException.notImplemented(SfnAction.LIST_STATE_MACHINES);
        assertThat(notImpl.getErrorType()).isEqualTo("NotImplementedException");
        assertThat(notImpl.getHttpStatus()).isEqualTo(501);
    }
}
