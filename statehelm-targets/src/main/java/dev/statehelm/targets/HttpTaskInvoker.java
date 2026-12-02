package dev.statehelm.targets;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executors;

/**
 * {@link TaskInvoker} implementation that dispatches tasks over HTTP/HTTPS using Java's
 * {@link HttpClient}.
 *
 * <p>Enforces {@code http}/{@code https} schemes only, connect-time {@link SsrfGuard} validation,
 * disabled redirects ({@link HttpClient.Redirect#NEVER}), per-request timeouts, and a hard cap on
 * response body size. Safe for concurrent use from virtual threads.
 */
public final class HttpTaskInvoker implements TaskInvoker {

    public static final String TASK_TOKEN_HEADER = "X-Statehelm-Task-Token";
    public static final String ERROR_TASK_FAILED = "States.TaskFailed";
    public static final String ERROR_TIMEOUT = "States.Timeout";
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 256 * 1024;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private static final int ERROR_SNIPPET_LIMIT = 512;

    private final SsrfGuard ssrfGuard;
    private final HttpClient httpClient;
    private final int maxResponseBytes;
    private final ObjectMapper objectMapper;

    public HttpTaskInvoker(SsrfGuard ssrfGuard) {
        this(ssrfGuard, defaultHttpClient(), DEFAULT_MAX_RESPONSE_BYTES, new ObjectMapper());
    }

    public HttpTaskInvoker(SsrfGuard ssrfGuard, int maxResponseBytes) {
        this(ssrfGuard, defaultHttpClient(), maxResponseBytes, new ObjectMapper());
    }

    public HttpTaskInvoker(
            SsrfGuard ssrfGuard,
            HttpClient httpClient,
            int maxResponseBytes,
            ObjectMapper objectMapper) {
        this.ssrfGuard = Objects.requireNonNull(ssrfGuard, "ssrfGuard must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive");
        }
        if (httpClient.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException(
                    "HttpClient must disable redirect following (Redirect.NEVER)");
        }
        this.maxResponseBytes = maxResponseBytes;
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(DEFAULT_TIMEOUT)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    @Override
    public InvocationResult invoke(InvocationRequest request) {
        if (request == null || request.resource() == null || request.resource().isBlank()) {
            return new InvocationResult.Failure(
                    ERROR_TASK_FAILED, "Invocation request or resource is blank");
        }

        URI uri;
        try {
            uri = URI.create(request.resource().trim());
        } catch (IllegalArgumentException e) {
            return new InvocationResult.Failure(
                    ERROR_TASK_FAILED, "Invalid target URI: " + e.getMessage());
        }

        if (!isSupportedScheme(uri)) {
            return new InvocationResult.Failure(
                    ERROR_TASK_FAILED, "Unsupported URI scheme: " + uri.getScheme());
        }

        try {
            ssrfGuard.resolveAndValidate(uri);
        } catch (SsrfBlockedException e) {
            return new InvocationResult.Failure(ERROR_TASK_FAILED, e.getMessage());
        }

        String requestBody;
        try {
            requestBody =
                    TaskPayloads.withTaskToken(
                            objectMapper, request.payloadJson(), request.taskToken());
        } catch (JsonProcessingException e) {
            return new InvocationResult.Failure(
                    ERROR_TASK_FAILED, "Invalid JSON payload: " + e.getMessage());
        }

        Duration effectiveTimeout = resolveTimeout(request.timeout());
        HttpRequest.Builder reqBuilder =
                HttpRequest.newBuilder(uri)
                        .timeout(effectiveTimeout)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8));
        if (request.taskToken() != null) {
            reqBuilder.header(TASK_TOKEN_HEADER, request.taskToken());
        }

        try {
            HttpResponse<InputStream> response =
                    httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            return handleResponse(response, request.taskToken() != null);
        } catch (HttpTimeoutException e) {
            return new InvocationResult.Failure(
                    ERROR_TIMEOUT, "HTTP request timed out after " + effectiveTimeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new InvocationResult.Failure(ERROR_TASK_FAILED, "HTTP invocation interrupted");
        } catch (IOException e) {
            return new InvocationResult.Failure(
                    ERROR_TASK_FAILED, "HTTP I/O error: " + e.getMessage());
        }
    }

    private InvocationResult handleResponse(
            HttpResponse<InputStream> response, boolean waitingForToken) throws IOException {
        int status = response.statusCode();
        String body;
        try (InputStream in = response.body()) {
            body = readBoundedUtf8(in);
        } catch (ResponseTooLargeException e) {
            return new InvocationResult.Failure(ERROR_TASK_FAILED, e.getMessage());
        }

        if (status >= 200 && status < 300) {
            if (waitingForToken) {
                return new InvocationResult.WaitingForToken();
            }
            return new InvocationResult.Success(body.isBlank() ? "{}" : body);
        }
        return new InvocationResult.Failure(ERROR_TASK_FAILED, formatHttpError(status, body));
    }

    private String readBoundedUtf8(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[Math.min(8192, maxResponseBytes + 1)];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxResponseBytes) {
                throw new ResponseTooLargeException(
                        "Response body exceeded maximum allowed size of "
                                + maxResponseBytes
                                + " bytes");
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static boolean isSupportedScheme(URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null) {
            return false;
        }
        String lower = scheme.toLowerCase(Locale.ROOT);
        return "http".equals(lower) || "https".equals(lower);
    }

    private static Duration resolveTimeout(Duration requested) {
        if (requested == null || requested.isZero() || requested.isNegative()) {
            return DEFAULT_TIMEOUT;
        }
        return requested;
    }

    private static String formatHttpError(int status, String body) {
        if (body == null || body.isBlank()) {
            return "HTTP " + status;
        }
        String snippet =
                body.length() > ERROR_SNIPPET_LIMIT
                        ? body.substring(0, ERROR_SNIPPET_LIMIT) + "..."
                        : body;
        return "HTTP " + status + ": " + snippet;
    }

    private static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException(String message) {
            super(message);
        }
    }
}
