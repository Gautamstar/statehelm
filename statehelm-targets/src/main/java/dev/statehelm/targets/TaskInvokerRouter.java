package dev.statehelm.targets;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Routes {@link InvocationRequest} instances to either the HTTP or SQS {@link TaskInvoker} based on
 * the target resource string.
 */
public final class TaskInvokerRouter implements TaskInvoker {

    private static final Pattern SQS_ARN_PATTERN =
            Pattern.compile("^arn:aws(?:-[a-z-]+)?:(?:sqs:|states:::sqs:).*", Pattern.CASE_INSENSITIVE);
    private static final Pattern SQS_HOST_PATTERN =
            Pattern.compile(
                    "^(?:sqs\\.[a-z0-9-]+\\.amazonaws\\.com(?:\\.cn)?|queue\\.amazonaws\\.com)$",
                    Pattern.CASE_INSENSITIVE);

    private final TaskInvoker httpInvoker;
    private final TaskInvoker sqsInvoker;

    public TaskInvokerRouter(TaskInvoker httpInvoker, TaskInvoker sqsInvoker) {
        this.httpInvoker = Objects.requireNonNull(httpInvoker, "httpInvoker must not be null");
        this.sqsInvoker = Objects.requireNonNull(sqsInvoker, "sqsInvoker must not be null");
    }

    @Override
    public InvocationResult invoke(InvocationRequest request) {
        if (request == null || request.resource() == null || request.resource().isBlank()) {
            return new InvocationResult.Failure(
                    HttpTaskInvoker.ERROR_TASK_FAILED, "Target resource is blank");
        }
        String resource = request.resource().trim();
        if (isSqsResource(resource)) {
            return sqsInvoker.invoke(request);
        }
        if (isHttpResource(resource)) {
            return httpInvoker.invoke(request);
        }
        return new InvocationResult.Failure(
                HttpTaskInvoker.ERROR_TASK_FAILED, "Unsupported target resource: " + resource);
    }

    /** Returns {@code true} if the resource identifies an SQS queue or SQS service integration. */
    public static boolean isSqsResource(String resource) {
        if (resource == null || resource.isBlank()) {
            return false;
        }
        String trimmed = resource.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("sqs://")) {
            return true;
        }
        if (SQS_ARN_PATTERN.matcher(trimmed).matches()) {
            return true;
        }
        URI uri = tryParseUri(trimmed);
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return false;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return false;
        }
        return SQS_HOST_PATTERN.matcher(uri.getHost()).matches();
    }

    /** Returns {@code true} if the resource is a non-SQS HTTP or HTTPS URL. */
    public static boolean isHttpResource(String resource) {
        if (resource == null || resource.isBlank() || isSqsResource(resource)) {
            return false;
        }
        URI uri = tryParseUri(resource.trim());
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return false;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        return "http".equals(scheme) || "https".equals(scheme);
    }

    private static URI tryParseUri(String raw) {
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
