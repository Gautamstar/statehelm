package dev.statehelm.asl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.error.AslRuntimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Recursive-descent parser and evaluator for ASL {@code States.*} intrinsic functions.
 */
public final class IntrinsicEvaluator {

    public static final int MAX_NESTING_DEPTH = 32;

    private static final Set<String> SUPPORTED_FUNCTIONS = Set.of(
            "States.Format",
            "States.UUID",
            "States.Array",
            "States.JsonToString",
            "States.StringToJson",
            "States.MathAdd");

    private final JsonPathEvaluator jsonPathEvaluator;
    private final ObjectMapper objectMapper;

    public IntrinsicEvaluator(JsonPathEvaluator jsonPathEvaluator) {
        this.jsonPathEvaluator = Objects.requireNonNull(jsonPathEvaluator, "jsonPathEvaluator must not be null");
        this.objectMapper = jsonPathEvaluator.objectMapper();
    }

    /**
     * Returns {@code true} if the expression looks like an ASL intrinsic call ({@code States.*}).
     */
    public static boolean isIntrinsic(String expression) {
        return expression != null && expression.trim().startsWith("States.");
    }

    /**
     * Validates an ASL intrinsic expression's syntax, nesting depth, and supported function names
     * without evaluating it against a payload.
     *
     * @throws AslRuntimeException with {@code States.IntrinsicFailure} if invalid
     */
    public static void validateSyntax(String expression) {
        if (expression == null || expression.isBlank()) {
            throw failure("Intrinsic expression must not be blank");
        }
        Expr.Call root = new Parser(expression).parseRootCall();
        validateCallNames(root);
    }

    private static void validateCallNames(Expr expr) {
        if (expr instanceof Expr.Call call) {
            if (!SUPPORTED_FUNCTIONS.contains(call.name())) {
                throw failure("Unsupported intrinsic function: " + call.name());
            }
            for (Expr arg : call.args()) {
                validateCallNames(arg);
            }
        }
    }

    /**
     * Parses and evaluates an ASL intrinsic expression against the given payload and context.
     *
     * @throws AslRuntimeException with {@code States.IntrinsicFailure} on syntax, arity, or type errors
     */
    public JsonNode evaluate(String expression, JsonNode payload, AslContext context) {
        if (expression == null || expression.isBlank()) {
            throw failure("Intrinsic expression must not be blank");
        }
        Parser parser = new Parser(expression);
        Expr ast = parser.parseRootCall();
        return evalExpr(ast, payload, context, 0);
    }

    private JsonNode evalExpr(Expr expr, JsonNode payload, AslContext context, int depth) {
        if (depth > MAX_NESTING_DEPTH) {
            throw failure("Intrinsic expression exceeds maximum nesting depth of " + MAX_NESTING_DEPTH);
        }
        return switch (expr) {
            case Expr.Call call -> evalCall(call, payload, context, depth);
            case Expr.StringLit str -> TextNode.valueOf(str.unescaped());
            case Expr.PathRef path -> evaluatePathArg(path.path(), payload, context);
            case Expr.NumberLit num -> num.node();
            case Expr.BoolLit bool -> BooleanNode.valueOf(bool.value());
            case Expr.NullLit ignored -> NullNode.instance;
        };
    }

    private JsonNode evaluatePathArg(String path, JsonNode payload, AslContext context) {
        try {
            return jsonPathEvaluator.evaluate(path, payload, context);
        } catch (AslRuntimeException e) {
            throw new AslRuntimeException(
                    "States.IntrinsicFailure",
                    "Failed to evaluate path argument '" + path + "': " + e.getCauseMessage(),
                    e);
        }
    }

    private JsonNode evalCall(Expr.Call call, JsonNode payload, AslContext context, int depth) {
        return switch (call.name()) {
            case "States.Format" -> evalFormat(call.args(), payload, context, depth);
            case "States.UUID" -> evalUuid(call.args());
            case "States.Array" -> evalArray(call.args(), payload, context, depth);
            case "States.JsonToString" -> evalJsonToString(call.args(), payload, context, depth);
            case "States.StringToJson" -> evalStringToJson(call.args(), payload, context, depth);
            case "States.MathAdd" -> evalMathAdd(call.args(), payload, context, depth);
            default -> throw failure("Unsupported intrinsic function: " + call.name());
        };
    }

    private JsonNode evalFormat(List<Expr> args, JsonNode payload, AslContext context, int depth) {
        if (args.isEmpty()) {
            throw failure("States.Format requires at least 1 argument");
        }
        List<JsonNode> evaluatedArgs = new ArrayList<>(args.size() - 1);
        for (int i = 1; i < args.size(); i++) {
            evaluatedArgs.add(evalExpr(args.get(i), payload, context, depth + 1));
        }

        Expr templateExpr = args.get(0);
        if (templateExpr instanceof Expr.StringLit lit) {
            return TextNode.valueOf(formatTemplate(lit.raw(), evaluatedArgs, true));
        }
        JsonNode templateNode = evalExpr(templateExpr, payload, context, depth + 1);
        if (!templateNode.isTextual()) {
            throw failure("States.Format first argument must be a string");
        }
        return TextNode.valueOf(formatTemplate(templateNode.asText(), evaluatedArgs, false));
    }

    private String formatTemplate(String template, List<JsonNode> args, boolean fromStringLiteral) {
        StringBuilder out = new StringBuilder(template.length());
        int argIndex = 0;
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c == '\\' && i + 1 < template.length()) {
                char next = template.charAt(i + 1);
                if (next == '{' || next == '}' || next == '\\' || (fromStringLiteral && next == '\'')) {
                    out.append(next);
                    i += 2;
                    continue;
                }
                if (fromStringLiteral) {
                    out.append(unescapeChar(next));
                    i += 2;
                    continue;
                }
            }
            if (c == '{' && i + 1 < template.length() && template.charAt(i + 1) == '}') {
                if (argIndex >= args.size()) {
                    throw failure("States.Format has more '{}' placeholders than arguments");
                }
                out.append(stringifyForFormat(args.get(argIndex++)));
                i += 2;
                continue;
            }
            out.append(c);
            i++;
        }
        if (argIndex != args.size()) {
            throw failure("States.Format expected " + argIndex + " arguments for placeholders, got " + args.size());
        }
        return out.toString();
    }

    private String stringifyForFormat(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        if (node.isTextual() || node.isNumber() || node.isBoolean()) {
            return node.asText();
        }
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw failure("Failed to serialize argument in States.Format", e);
        }
    }

    private JsonNode evalUuid(List<Expr> args) {
        if (!args.isEmpty()) {
            throw failure("States.UUID takes 0 arguments, got " + args.size());
        }
        return TextNode.valueOf(UUID.randomUUID().toString());
    }

    private JsonNode evalArray(List<Expr> args, JsonNode payload, AslContext context, int depth) {
        ArrayNode array = objectMapper.createArrayNode();
        for (Expr arg : args) {
            array.add(evalExpr(arg, payload, context, depth + 1));
        }
        return array;
    }

    private JsonNode evalJsonToString(List<Expr> args, JsonNode payload, AslContext context, int depth) {
        if (args.size() != 1) {
            throw failure("States.JsonToString requires exactly 1 argument, got " + args.size());
        }
        JsonNode value = evalExpr(args.get(0), payload, context, depth + 1);
        try {
            return TextNode.valueOf(objectMapper.writeValueAsString(value));
        } catch (JsonProcessingException e) {
            throw failure("States.JsonToString failed to serialize value", e);
        }
    }

    private JsonNode evalStringToJson(List<Expr> args, JsonNode payload, AslContext context, int depth) {
        if (args.size() != 1) {
            throw failure("States.StringToJson requires exactly 1 argument, got " + args.size());
        }
        JsonNode value = evalExpr(args.get(0), payload, context, depth + 1);
        if (!value.isTextual()) {
            throw failure("States.StringToJson argument must be a string");
        }
        String raw = value.asText();
        if (raw.isBlank()) {
            throw failure("States.StringToJson argument must not be empty or whitespace-only");
        }
        try {
            JsonNode parsed = objectMapper.reader(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
            return parsed == null ? NullNode.instance : parsed;
        } catch (JsonProcessingException e) {
            throw failure("States.StringToJson failed to parse JSON string: " + e.getOriginalMessage(), e);
        }
    }

    private JsonNode evalMathAdd(List<Expr> args, JsonNode payload, AslContext context, int depth) {
        if (args.size() != 2) {
            throw failure("States.MathAdd requires exactly 2 arguments, got " + args.size());
        }
        JsonNode left = evalExpr(args.get(0), payload, context, depth + 1);
        JsonNode right = evalExpr(args.get(1), payload, context, depth + 1);
        if (!left.isNumber() || !right.isNumber()) {
            throw failure("States.MathAdd requires numeric arguments");
        }
        if (left.isIntegralNumber() && right.isIntegralNumber()) {
            try {
                long sum = Math.addExact(left.asLong(), right.asLong());
                if (sum >= Integer.MIN_VALUE && sum <= Integer.MAX_VALUE) {
                    return IntNode.valueOf((int) sum);
                }
                return LongNode.valueOf(sum);
            } catch (ArithmeticException e) {
                throw failure("States.MathAdd integer overflow", e);
            }
        }
        return DoubleNode.valueOf(left.asDouble() + right.asDouble());
    }

    private static char unescapeChar(char escaped) {
        return switch (escaped) {
            case 'n' -> '\n';
            case 't' -> '\t';
            case 'r' -> '\r';
            default -> escaped;
        };
    }

    private static AslRuntimeException failure(String message) {
        return new AslRuntimeException("States.IntrinsicFailure", message);
    }

    private static AslRuntimeException failure(String message, Throwable cause) {
        return new AslRuntimeException("States.IntrinsicFailure", message, cause);
    }

    private sealed interface Expr
            permits Expr.Call, Expr.StringLit, Expr.PathRef, Expr.NumberLit, Expr.BoolLit, Expr.NullLit {
        record Call(String name, List<Expr> args) implements Expr {}
        record StringLit(String raw, String unescaped) implements Expr {}
        record PathRef(String path) implements Expr {}
        record NumberLit(JsonNode node) implements Expr {}
        record BoolLit(boolean value) implements Expr {}
        record NullLit() implements Expr {}
    }

    private static final class Parser {
        private final String input;
        private int pos;

        Parser(String input) {
            this.input = input;
            this.pos = 0;
        }

        Expr.Call parseRootCall() {
            skipWhitespace();
            Expr expr = parseExpression(0);
            skipWhitespace();
            if (pos != input.length()) {
                throw failure("Unexpected trailing characters at position " + pos + " in: " + input);
            }
            if (!(expr instanceof Expr.Call call)) {
                throw failure("Expected States.* intrinsic call in: " + input);
            }
            return call;
        }

        private Expr parseExpression(int depth) {
            if (depth > MAX_NESTING_DEPTH) {
                throw failure("Intrinsic expression exceeds maximum nesting depth of " + MAX_NESTING_DEPTH);
            }
            skipWhitespace();
            if (pos >= input.length()) {
                throw failure("Unexpected end of intrinsic expression");
            }
            char c = input.charAt(pos);
            if (c == '\'') {
                return parseStringLiteral();
            }
            if (c == '$') {
                return parsePathRef();
            }
            if (c == '-' || Character.isDigit(c)) {
                return parseNumber();
            }
            if (startsWithWord("true")) {
                pos += 4;
                return new Expr.BoolLit(true);
            }
            if (startsWithWord("false")) {
                pos += 5;
                return new Expr.BoolLit(false);
            }
            if (startsWithWord("null")) {
                pos += 4;
                return new Expr.NullLit();
            }
            if (input.startsWith("States.", pos)) {
                return parseCall(depth);
            }
            throw failure("Unexpected token at position " + pos + " in: " + input);
        }

        private Expr.Call parseCall(int depth) {
            int start = pos;
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (Character.isLetterOrDigit(c) || c == '.' || c == '_') {
                    pos++;
                } else {
                    break;
                }
            }
            String name = input.substring(start, pos);
            skipWhitespace();
            if (pos >= input.length() || input.charAt(pos) != '(') {
                throw failure("Expected '(' after function name '" + name + "'");
            }
            pos++; // consume '('
            skipWhitespace();

            List<Expr> args = new ArrayList<>();
            if (pos < input.length() && input.charAt(pos) == ')') {
                pos++; // consume ')'
                return new Expr.Call(name, args);
            }
            while (true) {
                args.add(parseExpression(depth + 1));
                skipWhitespace();
                if (pos >= input.length()) {
                    throw failure("Unterminated argument list for '" + name + "'");
                }
                char sep = input.charAt(pos);
                if (sep == ')') {
                    pos++;
                    break;
                }
                if (sep == ',') {
                    pos++;
                    continue;
                }
                throw failure("Expected ',' or ')' at position " + pos + " in: " + input);
            }
            return new Expr.Call(name, args);
        }

        private Expr.StringLit parseStringLiteral() {
            pos++; // consume opening '\''
            int rawStart = pos;
            StringBuilder unescaped = new StringBuilder();
            boolean closed = false;
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == '\\') {
                    if (pos + 1 >= input.length()) {
                        throw failure("Unterminated escape sequence in string literal");
                    }
                    char next = input.charAt(pos + 1);
                    unescaped.append(unescapeChar(next));
                    pos += 2;
                } else if (c == '\'') {
                    String raw = input.substring(rawStart, pos);
                    pos++; // consume closing '\''
                    closed = true;
                    return new Expr.StringLit(raw, unescaped.toString());
                } else {
                    unescaped.append(c);
                    pos++;
                }
            }
            if (!closed) {
                throw failure("Unterminated string literal in intrinsic expression");
            }
            throw failure("Unterminated string literal");
        }

        private Expr.PathRef parsePathRef() {
            int start = pos;
            int bracketDepth = 0;
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == '[') {
                    bracketDepth++;
                    pos++;
                } else if (c == ']') {
                    bracketDepth--;
                    if (bracketDepth < 0) {
                        throw failure("Unmatched ']' in path at position " + pos);
                    }
                    pos++;
                } else if (bracketDepth == 0 && (c == ',' || c == ')' || Character.isWhitespace(c))) {
                    break;
                } else {
                    pos++;
                }
            }
            if (bracketDepth != 0) {
                throw failure("Unclosed '[' in path argument");
            }
            String path = input.substring(start, pos);
            if ("$.".equals(path) || "$$.".equals(path)) {
                throw failure("Invalid path argument: " + path);
            }
            return new Expr.PathRef(path);
        }

        private Expr.NumberLit parseNumber() {
            int start = pos;
            if (input.charAt(pos) == '-') {
                pos++;
            }
            int digitsStart = pos;
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            if (pos == digitsStart) {
                throw failure("Invalid number at position " + start);
            }
            boolean isFloat = false;
            if (pos < input.length() && input.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
                if (pos == fracStart) {
                    throw failure("Invalid decimal number at position " + start);
                }
            }
            if (pos < input.length() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < input.length() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
                if (pos == expStart) {
                    throw failure("Invalid exponent in number at position " + start);
                }
            }
            String raw = input.substring(start, pos);
            try {
                if (isFloat) {
                    return new Expr.NumberLit(DoubleNode.valueOf(Double.parseDouble(raw)));
                }
                long val = Long.parseLong(raw);
                if (val >= Integer.MIN_VALUE && val <= Integer.MAX_VALUE) {
                    return new Expr.NumberLit(IntNode.valueOf((int) val));
                }
                return new Expr.NumberLit(LongNode.valueOf(val));
            } catch (NumberFormatException e) {
                throw failure("Invalid number literal: " + raw, e);
            }
        }

        private boolean startsWithWord(String word) {
            if (!input.startsWith(word, pos)) {
                return false;
            }
            int after = pos + word.length();
            if (after >= input.length()) {
                return true;
            }
            char next = input.charAt(after);
            return !Character.isLetterOrDigit(next) && next != '_';
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                pos++;
            }
        }
    }
}
