package dev.statehelm.targets;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

/**
 * {@link TaskInvoker} implementation that dispatches tasks over HTTP/HTTPS using Apache
 * HttpClient 5.
 *
 * <p>Enforces {@code http}/{@code https} schemes only, disabled redirects, per-request timeouts,
 * and a hard cap on response body size. The {@link SsrfGuard} is installed as the client's
 * {@link DnsResolver}, so the address that is validated is the very address the socket connects
 * to (closing the DNS-rebinding time-of-check/time-of-use gap), while TLS still verifies against
 * the original hostname. Requests execute on virtual threads.
 */
public final class HttpTaskInvoker implements TaskInvoker {

    public static final String TASK_TOKEN_HEADER = "X-Statehelm-Task-Token";
    public static final String ERROR_TASK_FAILED = "States.TaskFailed";
    public static final String ERROR_TIMEOUT = "States.Timeout";
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 256 * 1024;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    /**
     * Connection cap, in total and per host. The engine already limits how many steps run at once (200 per replica by
     * default), and this must not be lower: the client library's default of 5 per host makes further calls wait for a
     * connection until their own task timeout expires, without ever being sent.
     */
    private static final int MAX_CONNECTIONS = 200;

    private static final int ERROR_SNIPPET_LIMIT = 512;

    private final SsrfGuard ssrfGuard;
    private final CloseableHttpClient httpClient;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final int maxResponseBytes;
    private final ObjectMapper objectMapper;
    private final DemoTargetPolicy demoPolicy;
    private final CloseableHttpClient loopbackClient;

    public HttpTaskInvoker(SsrfGuard ssrfGuard) {
        this(ssrfGuard, DEFAULT_MAX_RESPONSE_BYTES, new ObjectMapper());
    }

    public HttpTaskInvoker(SsrfGuard ssrfGuard, int maxResponseBytes) {
        this(ssrfGuard, maxResponseBytes, new ObjectMapper());
    }

    public HttpTaskInvoker(SsrfGuard ssrfGuard, int maxResponseBytes, ObjectMapper objectMapper) {
        this(ssrfGuard, maxResponseBytes, objectMapper, null);
    }

    /**
     * @param demoPolicy when non-null (demo mode), every target is checked against it before any
     *     DNS lookup, and only its own-endpoint decision may use the loopback-only client
     */
    public HttpTaskInvoker(
            SsrfGuard ssrfGuard,
            int maxResponseBytes,
            ObjectMapper objectMapper,
            DemoTargetPolicy demoPolicy) {
        this.demoPolicy = demoPolicy;
        this.loopbackClient = demoPolicy == null ? null : buildLoopbackClient();
        this.ssrfGuard = Objects.requireNonNull(ssrfGuard, "ssrfGuard must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive");
        }
        this.maxResponseBytes = maxResponseBytes;
        this.httpClient = buildHttpClient(ssrfGuard);
    }

    /** Builds a client whose DNS lookups are validated by the guard inside the connect path. */
    private static CloseableHttpClient buildHttpClient(SsrfGuard guard) {
        HttpClientConnectionManager connectionManager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setMaxConnTotal(MAX_CONNECTIONS)
                        .setMaxConnPerRoute(MAX_CONNECTIONS)
                        .setDnsResolver(new GuardedDnsResolver(guard))
                        .setDefaultConnectionConfig(
                                ConnectionConfig.custom()
                                        .setConnectTimeout(Timeout.of(DEFAULT_TIMEOUT))
                                        .build())
                        .build();
        return HttpClients.custom()
                .setConnectionManager(connectionManager)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .build();
    }

    /** Client whose resolver can only ever answer for the literal {@code 127.0.0.1}. */
    private static CloseableHttpClient buildLoopbackClient() {
        HttpClientConnectionManager connectionManager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setMaxConnTotal(MAX_CONNECTIONS)
                        .setMaxConnPerRoute(MAX_CONNECTIONS)
                        .setDnsResolver(new LoopbackOnlyDnsResolver())
                        .setDefaultConnectionConfig(
                                ConnectionConfig.custom()
                                        .setConnectTimeout(Timeout.of(DEFAULT_TIMEOUT))
                                        .build())
                        .build();
        return HttpClients.custom()
                .setConnectionManager(connectionManager)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .build();
    }

    /** Resolves only {@link DemoTargetPolicy#SELF_HOST}; any other name fails to resolve. */
    private static final class LoopbackOnlyDnsResolver implements DnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            if (!DemoTargetPolicy.SELF_HOST.equals(host)) {
                throw new UnknownHostException("not a demo loopback host: " + host);
            }
            return new InetAddress[] {
                InetAddress.getByAddress(new byte[] {127, 0, 0, 1})
            };
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }
    }

    /** {@link DnsResolver} that validates every resolved address with the {@link SsrfGuard}. */
    private static final class GuardedDnsResolver implements DnsResolver {
        private final SsrfGuard guard;

        GuardedDnsResolver(SsrfGuard guard) {
            this.guard = guard;
        }

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            try {
                return guard.resolveAndValidateHost(host).toArray(new InetAddress[0]);
            } catch (SsrfBlockedException e) {
                UnknownHostException blocked = new UnknownHostException(e.getMessage());
                blocked.initCause(e);
                throw blocked;
            }
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }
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

        CloseableHttpClient client = httpClient;
        if (demoPolicy != null) {
            DemoTargetPolicy.Decision decision = demoPolicy.evaluate(uri);
            if (decision == DemoTargetPolicy.Decision.DENY) {
                return new InvocationResult.Failure(
                        ERROR_TASK_FAILED, DemoTargetPolicy.DENIED_MESSAGE);
            }
            uri = uri.normalize();
            if (decision == DemoTargetPolicy.Decision.SELF_LOOPBACK) {
                client = loopbackClient;
            }
        }
        if (client == httpClient) {
            try {
                ssrfGuard.resolveAndValidate(uri);
            } catch (SsrfBlockedException e) {
                return new InvocationResult.Failure(ERROR_TASK_FAILED, e.getMessage());
            }
        }
        final CloseableHttpClient chosenClient = client;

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
        HttpPost post = new HttpPost(uri);
        post.setHeader("Accept", "application/json");
        post.setEntity(new StringEntity(requestBody, ContentType.APPLICATION_JSON));
        post.setConfig(
                RequestConfig.custom()
                        .setRedirectsEnabled(false)
                        .setResponseTimeout(Timeout.of(effectiveTimeout))
                        .setConnectionRequestTimeout(Timeout.of(effectiveTimeout))
                        .build());
        if (request.taskToken() != null) {
            post.setHeader(TASK_TOKEN_HEADER, request.taskToken());
        }

        Future<InvocationResult> future =
                executor.submit(
                        () ->
                                chosenClient.execute(
                                        post,
                                        response ->
                                                handleResponse(response, request.taskToken() != null)));
        try {
            return future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return new InvocationResult.Failure(ERROR_TASK_FAILED, "HTTP invocation interrupted");
        } catch (ExecutionException e) {
            return mapFailure(e.getCause(), effectiveTimeout);
        }
    }

    private static InvocationResult mapFailure(Throwable cause, Duration timeout) {
        if (cause instanceof SocketTimeoutException
                || cause instanceof org.apache.hc.client5.http.ConnectTimeoutException
                || cause instanceof org.apache.hc.core5.http.ConnectionRequestTimeoutException) {
            return new InvocationResult.Failure(
                    ERROR_TIMEOUT, "HTTP request timed out after " + timeout);
        }
        if (cause instanceof UnknownHostException
                && cause.getCause() instanceof SsrfBlockedException blocked) {
            return new InvocationResult.Failure(ERROR_TASK_FAILED, blocked.getMessage());
        }
        if (cause instanceof ResponseTooLargeException) {
            return new InvocationResult.Failure(ERROR_TASK_FAILED, cause.getMessage());
        }
        return new InvocationResult.Failure(
                ERROR_TASK_FAILED, "HTTP I/O error: " + cause.getMessage());
    }

    private InvocationResult handleResponse(
            ClassicHttpResponse response, boolean waitingForToken) throws IOException {
        int status = response.getCode();
        HttpEntity entity = response.getEntity();
        String body;
        try (InputStream in = entity == null ? null : entity.getContent()) {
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
