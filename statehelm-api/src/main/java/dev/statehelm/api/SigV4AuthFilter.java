package dev.statehelm.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.error.AwsStepFunctionsException;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Servlet filter enforcing request body size limits in all modes and AWS SigV4 authentication on
 * Step Functions RPC and SSE endpoints when {@link StatehelmAuthProperties#mode()} is {@link AuthMode#SIGV4}.
 */
@Component
public class SigV4AuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(SigV4AuthFilter.class);

    private final StatehelmAuthProperties authProperties;
    private final SigV4Verifier verifier;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean devBypassWarningLogged = new AtomicBoolean(false);

    public SigV4AuthFilter(
            StatehelmAuthProperties authProperties,
            SigV4Verifier verifier,
            ObjectMapper objectMapper
    ) {
        this.authProperties = authProperties;
        this.verifier = verifier;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void logStartupAuthModeWarning() {
        if (authProperties.mode() == AuthMode.DEV_BYPASS && devBypassWarningLogged.compareAndSet(false, true)) {
            log.warn(
                    "SECURITY WARNING: statehelm.auth.mode=DEV_BYPASS is active — AWS SigV4 authentication is DISABLED. "
                            + "Do NOT expose this instance beyond localhost; set STATEHELM_AUTH_MODE=SIGV4 in non-local environments."
            );
        }
    }

    @Override
    protected void initFilterBean() throws ServletException {
        super.initFilterBean();
        logStartupAuthModeWarning();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null || path.contains("..")) {
            return false;
        }
        return path.equals("/actuator") || path.startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        AwsJsonProtocol.resolveRequestId(request);
        int maxBodyBytes = authProperties.maxRequestBodyBytes();

        BoundedCachedBodyRequestWrapper wrappedRequest;
        try {
            if (authProperties.mode() == AuthMode.SIGV4) {
                Map<String, List<String>> headers = extractHeaders(request);
                SigV4Verifier.VerifiedPreamble preamble = verifier.verifyHeaders(
                        request.getMethod(),
                        request.getRequestURI(),
                        request.getQueryString(),
                        headers
                );
                if (request.getContentLengthLong() > maxBodyBytes) {
                    throw BoundedCachedBodyRequestWrapper.payloadTooLarge(maxBodyBytes);
                }
                wrappedRequest = new BoundedCachedBodyRequestWrapper(request, maxBodyBytes);
                verifier.verifyPayloadAndSignature(preamble, wrappedRequest.getCachedBody());
            } else {
                if (request.getContentLengthLong() > maxBodyBytes) {
                    throw BoundedCachedBodyRequestWrapper.payloadTooLarge(maxBodyBytes);
                }
                wrappedRequest = new BoundedCachedBodyRequestWrapper(request, maxBodyBytes);
            }
        } catch (AwsStepFunctionsException ex) {
            AwsJsonProtocol.writeServletError(
                    request,
                    response,
                    objectMapper,
                    ex.getHttpStatus(),
                    ex.getErrorType(),
                    ex.getMessage()
            );
            return;
        }

        filterChain.doFilter(wrappedRequest, response);
    }

    private static Map<String, List<String>> extractHeaders(HttpServletRequest request) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        Enumeration<String> headerNames = request.getHeaderNames();
        if (headerNames != null) {
            while (headerNames.hasMoreElements()) {
                String name = headerNames.nextElement();
                List<String> values = Collections.list(request.getHeaders(name));
                headers.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>())
                        .addAll(values);
            }
        }
        if (!headers.containsKey("host")) {
            String serverName = request.getServerName();
            if (serverName != null && !serverName.isBlank()) {
                int port = request.getServerPort();
                boolean defaultPort = ("http".equalsIgnoreCase(request.getScheme()) && port == 80)
                        || ("https".equalsIgnoreCase(request.getScheme()) && port == 443)
                        || port <= 0;
                String fallbackHost = defaultPort ? serverName : serverName + ":" + port;
                headers.put("host", List.of(fallbackHost));
            }
        }
        return headers;
    }
}
