package dev.statehelm.core.asl;

import java.util.Objects;
import java.util.Optional;

/**
 * Represents an ASL reference/input/result/output path specification.
 *
 * <p>ASL distinguishes between an omitted path (defaults to root {@code "$"}), an explicit JSON
 * {@code null} ({@link Null}, which discards input/result), and a JSONPath expression string
 * ({@link Expression}).
 */
public sealed interface PathSpec permits PathSpec.Root, PathSpec.Null, PathSpec.Expression {

    /** Default ASL path ({@code "$"}), selecting the entire payload. */
    PathSpec ROOT = Root.INSTANCE;

    /** Explicit JSON {@code null} path, discarding input or ignoring task/pass results. */
    PathSpec NULL = Null.INSTANCE;

    /**
     * Parses a nullable ASL path string into a {@link PathSpec}.
     *
     * @param expr {@code null} for explicit JSON null, {@code "$"} for root, or a JSONPath expression
     * @return the corresponding {@link PathSpec}
     */
    static PathSpec of(String expr) {
        if (expr == null) {
            return NULL;
        }
        if ("$".equals(expr)) {
            return ROOT;
        }
        return new Expression(expr);
    }

    default boolean isRoot() {
        return this instanceof Root;
    }

    default boolean isNull() {
        return this instanceof Null;
    }

    default Optional<String> expression() {
        return switch (this) {
            case Root ignored -> Optional.of("$");
            case Null ignored -> Optional.empty();
            case Expression e -> Optional.of(e.path());
        };
    }

    /** Root path {@code "$"}. */
    record Root() implements PathSpec {
        public static final Root INSTANCE = new Root();
    }

    /** Explicit {@code null} path. */
    record Null() implements PathSpec {
        public static final Null INSTANCE = new Null();
    }

    /** Explicit non-root JSONPath or context path expression (for example {@code "$.order.id"}). */
    record Expression(String path) implements PathSpec {
        public Expression {
            Objects.requireNonNull(path, "path must not be null");
            if (path.isBlank()) {
                throw new IllegalArgumentException("path must not be blank");
            }
        }
    }
}
