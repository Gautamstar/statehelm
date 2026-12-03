package dev.statehelm.api.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.api.AwsJsonProtocol;
import dev.statehelm.api.ExecutionCommands;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Runs before authentication in demo mode. It tags each request with its client key, rate limits SSE
 * connects, and serves the built-in {@code /demo/*} task endpoints directly (so they are reachable by
 * the engine's own HTTP invoker without SigV4, and unreachable by anyone else).
 */
public final class DemoRequestFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DemoRequestFilter.class);
    private static final Pattern DELAY = Pattern.compile("^/demo/delay/(\\d{1,9})$");
    private static final Set<String> FORWARDING_HEADERS =
            Set.of("x-forwarded-for", "forwarded", "x-real-ip", "cf-connecting-ip", "cf-ray", "x-forwarded-host");
    static final long CALLBACK_DELAY_MILLIS = 1000;
    static final int MAX_DELAY_MILLIS = 5000;

    private final DemoClientResolver clients;
    private final TokenBucketRateLimiter sseLimiter;
    private final ObjectMapper mapper;
    private final Supplier<ExecutionCommands> commands;

    public DemoRequestFilter(DemoClientResolver clients, DemoProperties props, ObjectMapper mapper,
                             Supplier<ExecutionCommands> commands) {
        this.clients = clients;
        this.sseLimiter = new TokenBucketRateLimiter(props.sseConnectsPerMinute());
        this.mapper = mapper;
        this.commands = commands;
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String client = clients.resolve(request);
        request.setAttribute(DemoClientResolver.CLIENT_ATTRIBUTE, client);
        String path = request.getRequestURI();
        if (path.equals("/demo") || path.startsWith("/demo/")) {
            serveDemoEndpoint(request, response, path);
            return;
        }
        if (isSseConnect(request, path) && !sseLimiter.tryAcquire(client)) {
            AwsJsonProtocol.writeServletError(request, response, mapper, 400, "ThrottlingException",
                    "Demo mode limit reached for event stream connections; slow down and try again shortly");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isSseConnect(HttpServletRequest request, String path) {
        return "GET".equals(request.getMethod()) && path.startsWith("/api/executions/") && path.endsWith("/events");
    }

    private void serveDemoEndpoint(HttpServletRequest request, HttpServletResponse response, String path)
            throws IOException {
        if (!isInternalCaller(request) || !(request.getMethod().equals("GET") || request.getMethod().equals("POST"))) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        Matcher delay = DELAY.matcher(path);
        switch (path) {
            case "/demo/echo" -> echo(request, response);
            case "/demo/fail" -> json(response, 500, "{\"error\":\"demo failure\"}");
            case "/demo/callback-token" -> callbackToken(request, response);
            default -> {
                if (delay.matches()) {
                    delay(response, Long.parseLong(delay.group(1)));
                } else {
                    response.sendError(HttpServletResponse.SC_NOT_FOUND);
                }
            }
        }
    }

    /** Only the app calling itself over loopback; anything that came through a proxy or tunnel is refused. */
    private static boolean isInternalCaller(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        boolean loopback = "127.0.0.1".equals(remote) || "::1".equals(remote) || "0:0:0:0:0:0:0:1".equals(remote);
        if (!loopback) {
            return false;
        }
        var names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            if (FORWARDING_HEADERS.contains(names.nextElement().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private void echo(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String body = new String(request.getInputStream().readNBytes(65_536), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            body = mapper.writeValueAsString(mapper.createObjectNode().put("echo", true));
        }
        json(response, 200, body);
    }

    private void delay(HttpServletResponse response, long requested) throws IOException {
        long millis = Math.min(requested, MAX_DELAY_MILLIS);
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        json(response, 200, "{\"delayedMillis\":" + millis + "}");
    }

    private void callbackToken(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String token = request.getHeader("X-Statehelm-Task-Token");
        if (token == null || token.isBlank()) {
            json(response, 400, "{\"error\":\"missing X-Statehelm-Task-Token\"}");
            return;
        }
        Thread.ofVirtual().name("demo-callback").start(() -> completeAfterDelay(token));
        json(response, 200, "{\"accepted\":true}");
    }

    private void completeAfterDelay(String token) {
        try {
            Thread.sleep(CALLBACK_DELAY_MILLIS);
            commands.get().sendTaskSuccess(token, "{\"callback\":true}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.warn("Demo callback for token failed: {}", e.getMessage());
        }
    }

    private static void json(HttpServletResponse response, int status, String body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    }
}
