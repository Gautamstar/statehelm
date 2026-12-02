package dev.statehelm.core.asl;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Objects;

/**
 * Boolean expression tree node for an ASL {@code Choice} rule.
 *
 * <p>Top-level rules inside {@code Choices} carry a non-null {@code next} target state; nested
 * rules inside {@code And}, {@code Or}, or {@code Not} leave {@code next} as {@code null}.
 */
public sealed interface ChoiceRule
        permits ChoiceRule.AndRule, ChoiceRule.OrRule, ChoiceRule.NotRule, ChoiceRule.ComparisonRule {

    String next();

    record AndRule(List<ChoiceRule> rules, String next) implements ChoiceRule {
        public AndRule {
            rules = rules == null ? List.of() : List.copyOf(rules);
        }
    }

    record OrRule(List<ChoiceRule> rules, String next) implements ChoiceRule {
        public OrRule {
            rules = rules == null ? List.of() : List.copyOf(rules);
        }
    }

    record NotRule(ChoiceRule rule, String next) implements ChoiceRule {
        public NotRule {
            Objects.requireNonNull(rule, "rule must not be null");
        }
    }

    record ComparisonRule(
            String variable,
            ComparisonOperator operator,
            JsonNode expectedValue,
            String next
    ) implements ChoiceRule {
        public ComparisonRule {
            Objects.requireNonNull(variable, "variable must not be null");
            Objects.requireNonNull(operator, "operator must not be null");
            expectedValue = expectedValue == null ? null : expectedValue.deepCopy();
        }
    }
}
