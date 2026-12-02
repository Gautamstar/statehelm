package dev.statehelm.asl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.error.AslRuntimeException;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class IntrinsicEvaluatorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JsonPathEvaluator jsonPath = new JsonPathEvaluator(mapper);
    private final IntrinsicEvaluator intrinsics = new IntrinsicEvaluator(jsonPath);
    private final AslContext context = AslContext.initial(
            "exec-id", "exec-name", mapper.createObjectNode(), "role",
            Instant.parse("2026-12-01T00:00:00Z"), "sm-id", "sm-name", "First");

    @Test
    void evaluatesNestedCallsAndEscapes() throws Exception {
        JsonNode payload = mapper.readTree("{\"a\":1,\"b\":2,\"name\":\"Ada\"}");
        JsonNode res = intrinsics.evaluate(
                "States.Format('hi \\'{}\\' sum=\\{\\} arr={}', $.name, States.JsonToString(States.Array($.a, $.b, null)))",
                payload,
                context);
        assertThat(res.asText()).isEqualTo("hi 'Ada' sum={} arr=[1,2,null]");
    }

    @Test
    void evaluatesMathAddAndJsonConversions() throws Exception {
        JsonNode payload = mapper.readTree("{\"n\":5,\"raw\":\"{\\\"k\\\":1}\"}");
        assertThat(intrinsics.evaluate("States.MathAdd($.n, -8)", payload, context).asInt()).isEqualTo(-3);
        assertThat(intrinsics.evaluate("States.StringToJson($.raw)", payload, context).get("k").asInt()).isEqualTo(1);
    }

    @Test
    void throwsIntrinsicFailureOnInvalidArityOrSyntax() throws Exception {
        JsonNode payload = mapper.readTree("{}");
        assertThatThrownBy(() -> intrinsics.evaluate("States.UUID('extra')", payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.IntrinsicFailure"));

        assertThatThrownBy(() -> intrinsics.evaluate("States.Format('unclosed", payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.IntrinsicFailure"));

        assertThatThrownBy(() -> intrinsics.evaluate("States.MathAdd('notANum', 1)", payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.IntrinsicFailure"));
    }

    @Test
    void rejectsDeeplyNestedIntrinsicsWithoutStackOverflow() throws Exception {
        JsonNode payload = mapper.readTree("{}");
        String deep = "States.Array(".repeat(20_000);
        assertThatThrownBy(() -> intrinsics.evaluate(deep, payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.IntrinsicFailure"));
    }

    @Test
    void rejectsMathAddOverflowAndInvalidStringToJson() throws Exception {
        JsonNode payload = mapper.readTree("{\"max\":9223372036854775807,\"blank\":\"   \",\"trailing\":\"{\\\"a\\\":1} garbage\"}");
        assertThatThrownBy(() -> intrinsics.evaluate("States.MathAdd($.max, 1)", payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.IntrinsicFailure"));

        assertThatThrownBy(() -> intrinsics.evaluate("States.StringToJson($.blank)", payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.IntrinsicFailure"));

        assertThatThrownBy(() -> intrinsics.evaluate("States.StringToJson($.trailing)", payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.IntrinsicFailure"));
    }
}
