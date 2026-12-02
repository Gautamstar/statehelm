package dev.statehelm.core.asl;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * All ASL Choice state comparison and type-checking operators.
 */
public enum ComparisonOperator {
    STRING_EQUALS("StringEquals", false),
    STRING_EQUALS_PATH("StringEqualsPath", true),
    STRING_LESS_THAN("StringLessThan", false),
    STRING_LESS_THAN_PATH("StringLessThanPath", true),
    STRING_GREATER_THAN("StringGreaterThan", false),
    STRING_GREATER_THAN_PATH("StringGreaterThanPath", true),
    STRING_LESS_THAN_EQUALS("StringLessThanEquals", false),
    STRING_LESS_THAN_EQUALS_PATH("StringLessThanEqualsPath", true),
    STRING_GREATER_THAN_EQUALS("StringGreaterThanEquals", false),
    STRING_GREATER_THAN_EQUALS_PATH("StringGreaterThanEqualsPath", true),
    STRING_MATCHES("StringMatches", false),

    NUMERIC_EQUALS("NumericEquals", false),
    NUMERIC_EQUALS_PATH("NumericEqualsPath", true),
    NUMERIC_LESS_THAN("NumericLessThan", false),
    NUMERIC_LESS_THAN_PATH("NumericLessThanPath", true),
    NUMERIC_GREATER_THAN("NumericGreaterThan", false),
    NUMERIC_GREATER_THAN_PATH("NumericGreaterThanPath", true),
    NUMERIC_LESS_THAN_EQUALS("NumericLessThanEquals", false),
    NUMERIC_LESS_THAN_EQUALS_PATH("NumericLessThanEqualsPath", true),
    NUMERIC_GREATER_THAN_EQUALS("NumericGreaterThanEquals", false),
    NUMERIC_GREATER_THAN_EQUALS_PATH("NumericGreaterThanEqualsPath", true),

    BOOLEAN_EQUALS("BooleanEquals", false),
    BOOLEAN_EQUALS_PATH("BooleanEqualsPath", true),

    TIMESTAMP_EQUALS("TimestampEquals", false),
    TIMESTAMP_EQUALS_PATH("TimestampEqualsPath", true),
    TIMESTAMP_LESS_THAN("TimestampLessThan", false),
    TIMESTAMP_LESS_THAN_PATH("TimestampLessThanPath", true),
    TIMESTAMP_GREATER_THAN("TimestampGreaterThan", false),
    TIMESTAMP_GREATER_THAN_PATH("TimestampGreaterThanPath", true),
    TIMESTAMP_LESS_THAN_EQUALS("TimestampLessThanEquals", false),
    TIMESTAMP_LESS_THAN_EQUALS_PATH("TimestampLessThanEqualsPath", true),
    TIMESTAMP_GREATER_THAN_EQUALS("TimestampGreaterThanEquals", false),
    TIMESTAMP_GREATER_THAN_EQUALS_PATH("TimestampGreaterThanEqualsPath", true),

    IS_NULL("IsNull", false),
    IS_PRESENT("IsPresent", false),
    IS_NUMERIC("IsNumeric", false),
    IS_STRING("IsString", false),
    IS_BOOLEAN("IsBoolean", false),
    IS_TIMESTAMP("IsTimestamp", false);

    private static final Map<String, ComparisonOperator> BY_KEY = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(ComparisonOperator::aslKey, Function.identity()));

    private final String aslKey;
    private final boolean pathOperator;

    ComparisonOperator(String aslKey, boolean pathOperator) {
        this.aslKey = aslKey;
        this.pathOperator = pathOperator;
    }

    public String aslKey() {
        return aslKey;
    }

    public boolean isPathOperator() {
        return pathOperator;
    }

    public static Optional<ComparisonOperator> fromAslKey(String key) {
        return Optional.ofNullable(BY_KEY.get(key));
    }
}
