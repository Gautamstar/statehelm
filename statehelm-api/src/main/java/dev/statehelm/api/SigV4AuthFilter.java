package dev.statehelm.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.error.AwsStepFunctionsException;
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
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Servlet filter enforcing AWS SigV4 authentication on Step Functions RPC endpoints when
 * {@link StatehelmAuthProperties#mode()} is {@link AuthMode#SIGV4}.
 */
@Component
public class SigV4AuthFilter extends OncePerRequestFilter {

    private final StatehelmAuthProperties authProperties;
    private final SigV4Verifier verifier;
    private final ObjectMapper objectMapper;

    public SigV4AuthFilter(
            StatehelmAuthProperties authProperties,
            SigV4Verifier verifier,
            ObjectMapper objectMapper
    ) {
        this.authProperties = authProperties;
        this.verifier = verifier;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (authProperties.mode() == AuthMode.DEV_BYPASS) {
            return true;
        }
        String path = request.getRequestURI();
        if (path == null) {
            return false;
        }
        return path.equals("/actuator")
                || path.startsWith("/actuator/")
                || path.startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        AwsJsonProtocol.resolveRequestId(request);

        BoundedCachedBodyRequestWrapper wrappedRequest;
        try {
            wrappedRequest = new BoundedCachedBodyRequestWrapper(request);
            SigV4Verifier.SigV4Request sigV4Request = toSigV4Request(wrappedRequest);
            verifier.verify(sigV4Request);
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

    private static SigV4Verifier.SigV4Request toSigV4Request(BoundedCachedBodyRequestWrapper request) {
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

        return new SigV4Verifier.SigV4Request(
                request.getMethod(),
                request.getRequestURI(),
                request.getQueryString(),
                headers,
                request.getCachedBody()
        );
    }
}
