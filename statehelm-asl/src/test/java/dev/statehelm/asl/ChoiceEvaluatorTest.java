package dev.statehelm.asl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.TextNode;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.ChoiceRule;
import dev.statehelm.core.asl.ComparisonOperator;
import dev.statehelm.core.error.AslRuntimeException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ChoiceEvaluatorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ChoiceEvaluator evaluator = new ChoiceEvaluator(new JsonPathEvaluator(mapper));
    private final AslContext context = AslContext.initial(
            "exec-id", "exec-name", mapper.createObjectNode(), "role",
            Instant.parse("2026-12-01T00:00:00Z"), "sm-id", "sm-name", "First");

    @Test
    void enforcesStrictTypeGuardsWithoutThrowing() throws Exception {
        JsonNode payload = mapper.readTree("{\"strNum\":\"42\",\"num\":42}");
        ChoiceRule numericOnString = new ChoiceRule.ComparisonRule(
                "$.strNum", ComparisonOperator.NUMERIC_EQUALS, IntNode.valueOf(42), "Next");
        ChoiceRule stringOnNumber = new ChoiceRule.ComparisonRule(
                "$.num", ComparisonOperator.STRING_EQUALS, TextNode.valueOf("42"), "Next");

        assertThat(evaluator.matches(numericOnString, payload, context)).isFalse();
        assertThat(evaluator.matches(stringOnNumber, payload, context)).isFalse();
    }

    @Test
    void evaluatesStringMatchesWithEscapedWildcardAndBackslash() throws Exception {
        JsonNode payload = mapper.readTree("{\"a\":\"literal*star\\\\slash-end\",\"b\":\"literalXstar\\\\slash-end\"}");
        ChoiceRule rule = new ChoiceRule.ComparisonRule(
                "$.a", ComparisonOperator.STRING_MATCHES, TextNode.valueOf("literal\\*star\\\\slash-*"), "Next");
        ChoiceRule nonMatching = new ChoiceRule.ComparisonRule(
                "$.b", ComparisonOperator.STRING_MATCHES, TextNode.valueOf("literal\\*star\\\\slash-*"), "Next");

        assertThat(evaluator.matches(rule, payload, context)).isTrue();
        assertThat(evaluator.matches(nonMatching, payload, context)).isFalse();
    }

    @Test
    void evaluatesTimestampComparisonsAndTypeChecks() throws Exception {
        JsonNode payload = mapper.readTree("{\"ts\":\"2026-06-01T12:00:00Z\",\"ref\":\"2026-01-01T00:00:00Z\"}");
        ChoiceRule rule = new ChoiceRule.AndRule(
                List.of(
                        new ChoiceRule.ComparisonRule("$.ts", ComparisonOperator.IS_TIMESTAMP, BooleanNode.TRUE, null),
                        new ChoiceRule.ComparisonRule("$.ts", ComparisonOperator.TIMESTAMP_GREATER_THAN_PATH, TextNode.valueOf("$.ref"), null)
                ),
                "Next");
        assertThat(evaluator.matches(rule, payload, context)).isTrue();
    }

    @Test
    @Timeout(2)
    void stringMatchesDoesNotReDoSOnLongNonMatchingInput() throws Exception {
        String largeInput = "foo bar ".repeat(3000);
        JsonNode payload = mapper.createObjectNode().put("s", largeInput);
        ChoiceRule rule = new ChoiceRule.ComparisonRule(
                "$.s", ComparisonOperator.STRING_MATCHES, TextNode.valueOf("*foo*bar*baz*"), "Next");
        assertThat(evaluator.matches(rule, payload, context)).isFalse();
    }

    @Test
    void throwsStatesRuntimeOnMissingValueComparisonPathsWhileKeepingTypeChecksSafe() throws Exception {
        JsonNode payload = mapper.readTree("{\"present\":\"hello\"}");

        ChoiceRule missingVar = new ChoiceRule.ComparisonRule(
                "$.missing", ComparisonOperator.STRING_EQUALS, TextNode.valueOf("x"), "Next");
        assertThatThrownBy(() -> evaluator.matches(missingVar, payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode()).isEqualTo("States.Runtime"));

        ChoiceRule missingPathOperand = new ChoiceRule.ComparisonRule(
                "$.present", ComparisonOperator.STRING_EQUALS_PATH, TextNode.valueOf("$.missingTarget"), "Next");
        assertThatThrownBy(() -> evaluator.matches(missingPathOperand, payload, context))
                .isInstanceOf(AslRuntimeException.class)
                .satisfies(ex -> assertThat(((AslRuntimeException) ex).getErrorCode()).isEqualTo("States.Runtime"));

        ChoiceRule isPresentFalse = new ChoiceRule.ComparisonRule(
                "$.missing", ComparisonOperator.IS_PRESENT, BooleanNode.FALSE, "Next");
        ChoiceRule isStringOnMissing = new ChoiceRule.ComparisonRule(
                "$.missing", ComparisonOperator.IS_STRING, BooleanNode.TRUE, "Next");
        assertThat(evaluator.matches(isPresentFalse, payload, context)).isTrue();
        assertThat(evaluator.matches(isStringOnMissing, payload, context)).isFalse();
    }
}
