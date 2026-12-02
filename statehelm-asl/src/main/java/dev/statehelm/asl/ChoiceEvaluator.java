package dev.statehelm.asl;

import com.fasterxml.jackson.databind.JsonNode;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.ChoiceRule;
import dev.statehelm.core.asl.ComparisonOperator;
import dev.statehelm.core.error.AslRuntimeException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Objects;

/**
 * Evaluates ASL {@link ChoiceRule} trees against state input ({@code $}) and context ({@code $$}),
 * supporting all 39 {@link ComparisonOperator}s with strict ASL type guards.
 */
public final class ChoiceEvaluator {

    private final JsonPathEvaluator jsonPathEvaluator;

    public ChoiceEvaluator(JsonPathEvaluator jsonPathEvaluator) {
        this.jsonPathEvaluator = Objects.requireNonNull(jsonPathEvaluator, "jsonPathEvaluator must not be null");
    }

    /**
     * Evaluates a {@link ChoiceRule} tree and returns whether it matches.
     */
    public boolean matches(ChoiceRule rule, JsonNode payload, AslContext context) {
        Objects.requireNonNull(rule, "rule must not be null");
        return switch (rule) {
            case ChoiceRule.AndRule and -> {
                for (ChoiceRule sub : and.rules()) {
                    if (!matches(sub, payload, context)) {
                        yield false;
                    }
                }
                yield true;
            }
            case ChoiceRule.OrRule or -> {
                for (ChoiceRule sub : or.rules()) {
                    if (matches(sub, payload, context)) {
                        yield true;
                    }
                }
                yield false;
            }
            case ChoiceRule.NotRule not -> !matches(not.rule(), payload, context);
            case ChoiceRule.ComparisonRule cmp -> matchesComparison(cmp, payload, context);
        };
    }

    private boolean matchesComparison(
            ChoiceRule.ComparisonRule cmp, JsonNode payload, AslContext context) {
        ComparisonOperator op = cmp.operator();
        String variable = cmp.variable();
        boolean present = jsonPathEvaluator.isPresent(variable, payload, context);

        if (op == ComparisonOperator.IS_PRESENT) {
            return cmp.expectedValue() != null
                    && cmp.expectedValue().isBoolean()
                    && present == cmp.expectedValue().asBoolean();
        }
        if (!present) {
            if (isTypeCheckOperator(op)) {
                return false;
            }
            throw new AslRuntimeException(
                    "States.Runtime",
                    "Choice rule Variable path '" + variable + "' not found in payload/context");
        }

        JsonNode actual = jsonPathEvaluator.evaluate(variable, payload, context);
        JsonNode expected = resolveExpected(cmp, payload, context);
        if (expected == null) {
            return false;
        }

        return switch (op) {
            case IS_NULL -> expected.isBoolean() && actual.isNull() == expected.asBoolean();
            case IS_NUMERIC -> expected.isBoolean() && actual.isNumber() == expected.asBoolean();
            case IS_STRING -> expected.isBoolean() && actual.isTextual() == expected.asBoolean();
            case IS_BOOLEAN -> expected.isBoolean() && actual.isBoolean() == expected.asBoolean();
            case IS_TIMESTAMP -> expected.isBoolean() && isTimestamp(actual) == expected.asBoolean();
            case IS_PRESENT -> throw new IllegalStateException("Handled above");

            case BOOLEAN_EQUALS, BOOLEAN_EQUALS_PATH ->
                    actual.isBoolean() && expected.isBoolean() && actual.asBoolean() == expected.asBoolean();

            case STRING_EQUALS, STRING_EQUALS_PATH -> compareStrings(actual, expected, cmpResult -> cmpResult == 0);
            case STRING_LESS_THAN, STRING_LESS_THAN_PATH -> compareStrings(actual, expected, cmpResult -> cmpResult < 0);
            case STRING_GREATER_THAN, STRING_GREATER_THAN_PATH -> compareStrings(actual, expected, cmpResult -> cmpResult > 0);
            case STRING_LESS_THAN_EQUALS, STRING_LESS_THAN_EQUALS_PATH -> compareStrings(actual, expected, cmpResult -> cmpResult <= 0);
            case STRING_GREATER_THAN_EQUALS, STRING_GREATER_THAN_EQUALS_PATH -> compareStrings(actual, expected, cmpResult -> cmpResult >= 0);
            case STRING_MATCHES -> matchesWildcard(actual, expected);

            case NUMERIC_EQUALS, NUMERIC_EQUALS_PATH -> compareNumbers(actual, expected, cmpResult -> cmpResult == 0);
            case NUMERIC_LESS_THAN, NUMERIC_LESS_THAN_PATH -> compareNumbers(actual, expected, cmpResult -> cmpResult < 0);
            case NUMERIC_GREATER_THAN, NUMERIC_GREATER_THAN_PATH -> compareNumbers(actual, expected, cmpResult -> cmpResult > 0);
            case NUMERIC_LESS_THAN_EQUALS, NUMERIC_LESS_THAN_EQUALS_PATH -> compareNumbers(actual, expected, cmpResult -> cmpResult <= 0);
            case NUMERIC_GREATER_THAN_EQUALS, NUMERIC_GREATER_THAN_EQUALS_PATH -> compareNumbers(actual, expected, cmpResult -> cmpResult >= 0);

            case TIMESTAMP_EQUALS, TIMESTAMP_EQUALS_PATH -> compareTimestamps(actual, expected, cmpResult -> cmpResult == 0);
            case TIMESTAMP_LESS_THAN, TIMESTAMP_LESS_THAN_PATH -> compareTimestamps(actual, expected, cmpResult -> cmpResult < 0);
            case TIMESTAMP_GREATER_THAN, TIMESTAMP_GREATER_THAN_PATH -> compareTimestamps(actual, expected, cmpResult -> cmpResult > 0);
            case TIMESTAMP_LESS_THAN_EQUALS, TIMESTAMP_LESS_THAN_EQUALS_PATH -> compareTimestamps(actual, expected, cmpResult -> cmpResult <= 0);
            case TIMESTAMP_GREATER_THAN_EQUALS, TIMESTAMP_GREATER_THAN_EQUALS_PATH -> compareTimestamps(actual, expected, cmpResult -> cmpResult >= 0);
        };
    }

    private static boolean isTypeCheckOperator(ComparisonOperator op) {
        return switch (op) {
            case IS_PRESENT, IS_NULL, IS_NUMERIC, IS_STRING, IS_BOOLEAN, IS_TIMESTAMP -> true;
            default -> false;
        };
    }

    private JsonNode resolveExpected(
            ChoiceRule.ComparisonRule cmp, JsonNode payload, AslContext context) {
        JsonNode rawExpected = cmp.expectedValue();
        if (!cmp.operator().isPathOperator()) {
            return rawExpected;
        }
        if (rawExpected == null || !rawExpected.isTextual()) {
            throw new AslRuntimeException(
                    "States.Runtime",
                    "Choice path operator " + cmp.operator().aslKey() + " requires a string path");
        }
        String path = rawExpected.asText();
        if (!jsonPathEvaluator.isPresent(path, payload, context)) {
            throw new AslRuntimeException(
                    "States.Runtime",
                    "Choice rule path operand '" + path + "' not found in payload/context");
        }
        return jsonPathEvaluator.evaluate(path, payload, context);
    }

    private boolean compareStrings(JsonNode actual, JsonNode expected, java.util.function.IntPredicate pred) {
        if (!actual.isTextual() || !expected.isTextual()) {
            return false;
        }
        return pred.test(actual.asText().compareTo(expected.asText()));
    }

    private boolean compareNumbers(JsonNode actual, JsonNode expected, java.util.function.IntPredicate pred) {
        if (!actual.isNumber() || !expected.isNumber()) {
            return false;
        }
        BigDecimal left = actual.decimalValue();
        BigDecimal right = expected.decimalValue();
        return pred.test(left.compareTo(right));
    }

    private boolean compareTimestamps(JsonNode actual, JsonNode expected, java.util.function.IntPredicate pred) {
        Instant left = parseTimestamp(actual);
        Instant right = parseTimestamp(expected);
        if (left == null || right == null) {
            return false;
        }
        return pred.test(left.compareTo(right));
    }

    private boolean isTimestamp(JsonNode node) {
        return parseTimestamp(node) != null;
    }

    private Instant parseTimestamp(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(node.asText()).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private boolean matchesWildcard(JsonNode actual, JsonNode expected) {
        if (!actual.isTextual() || !expected.isTextual()) {
            return false;
        }
        return matchesGlob(actual.asText(), expected.asText());
    }

    /**
     * Linear two-pointer glob matcher supporting {@code *} (zero or more chars),
     * {@code \*} (literal {@code *}), and {@code \\} (literal {@code \}).
     */
    private static boolean matchesGlob(String text, String pattern) {
        int ti = 0;
        int pi = 0;
        int starPatternIdx = -1;
        int starTextIdx = 0;

        while (ti < text.length()) {
            if (pi < pattern.length()) {
                char pc = pattern.charAt(pi);
                if (pc == '\\' && pi + 1 < pattern.length()) {
                    char next = pattern.charAt(pi + 1);
                    if (next == '*' || next == '\\') {
                        if (text.charAt(ti) == next) {
                            ti++;
                            pi += 2;
                            continue;
                        }
                        // Mismatch on escaped literal; fall through to star backtrack.
                        if (starPatternIdx != -1) {
                            pi = starPatternIdx + 1;
                            starTextIdx++;
                            ti = starTextIdx;
                            continue;
                        }
                        return false;
                    }
                }
                if (pc == '*') {
                    starPatternIdx = pi;
                    starTextIdx = ti;
                    pi++;
                    continue;
                }
                if (pc == text.charAt(ti)) {
                    ti++;
                    pi++;
                    continue;
                }
            }
            if (starPatternIdx != -1) {
                pi = starPatternIdx + 1;
                starTextIdx++;
                ti = starTextIdx;
            } else {
                return false;
            }
        }

        while (pi < pattern.length() && pattern.charAt(pi) == '*') {
            pi++;
        }
        return pi == pattern.length();
    }
}
