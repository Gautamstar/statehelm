package dev.statehelm.asl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.PathSpec;
import dev.statehelm.core.error.AslRuntimeException;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class JsonPathEvaluatorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JsonPathEvaluator evaluator = new JsonPathEvaluator(mapper);
    private final AslContext context = AslContext.initial(
            "exec-id", "exec-name", mapper.createObjectNode(), "role",
            Instant.parse("2026-12-01T00:00:00Z"), "sm-id", "sm-name", "First");

    @Test
    void doesNotMutateRawInputOnResultPathMerge() throws Exception {
        JsonNode rawInput = mapper.readTree("{\"order\":{\"id\":1}}");
        JsonNode result = mapper.readTree("{\"ok\":true}");

        JsonNode merged = evaluator.applyResultPath(PathSpec.of("$.meta.status"), rawInput, result);

        assertThat(rawInput.has("meta")).isFalse();
        assertThat(merged.at("/meta/status/ok").asBoolean()).isTrue();
        assertThat(merged.at("/order/id").asInt()).isEqualTo(1);
    }

    @Test
    void throwsResultPathMatchFailureWhenIntermediateIsNonObject() throws Exception {
        JsonNode rawInput = mapper.readTree("{\"meta\":\"not-an-object\"}");
        JsonNode result = mapper.readTree("{\"ok\":true}");

        assertThatThrownBy(() -> evaluator.applyResultPath(PathSpec.of("$.meta.status"), rawInput, result))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode())
                        .isEqualTo("States.ResultPathMatchFailure"));
    }

    @Test
    void distinguishesPresentNullFromMissingPath() throws Exception {
        JsonNode payload = mapper.readTree("{\"presentNull\":null}");

        assertThat(evaluator.isPresent("$.presentNull", payload, context)).isTrue();
        assertThat(evaluator.evaluate("$.presentNull", payload, context).isNull()).isTrue();
        assertThat(evaluator.isPresent("$.missing", payload, context)).isFalse();
    }

    @Test
    void evaluatesContextPaths() {
        JsonNode payload = mapper.createObjectNode();
        assertThat(evaluator.evaluate("$$.Execution.Name", payload, context).asText()).isEqualTo("exec-name");
        assertThat(evaluator.evaluate("$$.StateMachine.Name", payload, context).asText()).isEqualTo("sm-name");
    }
}
