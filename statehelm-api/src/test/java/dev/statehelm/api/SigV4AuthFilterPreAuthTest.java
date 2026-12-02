package dev.statehelm.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SigV4AuthFilterPreAuthTest {

    private static final Instant FIXED_TIME = Instant.parse("2026-12-01T20:00:00Z");
    private static final String ACCESS_KEY = "AKIA_PREAUTH";
    private static final String SECRET_KEY = "preauth-secret-key";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void sigv4RejectsUnsignedOversizedRequestWith403WithoutReadingBodyStream() throws Exception {
        SigV4AuthFilter filter = buildFilter(AuthMode.SIGV4);

        MockHttpServletRequest rawRequest = new MockHttpServletRequest("POST", "/");
        rawRequest.addHeader("Host", "localhost");
        rawRequest.addHeader("Content-Type", "application/x-amz-json-1.0");
        rawRequest.addHeader("X-Amz-Target", "AWSStepFunctions.CreateStateMachine");
        rawRequest.addHeader("Content-Length", String.valueOf(2 * 1024 * 1024));

        HttpServletRequest unreadGuardRequest = failOnBodyRead(rawRequest, 2L * 1024 * 1024);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainInvoked = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> chainInvoked.set(true);

        filter.doFilter(unreadGuardRequest, response, chain);

        assertThat(chainInvoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getHeader("x-amzn-RequestId")).isNotBlank();
        JsonNode json = objectMapper.readTree(response.getContentAsByteArray());
        assertThat(json.get("__type").asText()).isEqualTo("MissingAuthenticationTokenException");
    }

    @Test
    void sigv4RejectsUnknownKeyAndExpiredTimestampBeforeReadingBodyStream() throws Exception {
        SigV4AuthFilter filter = buildFilter(AuthMode.SIGV4);
        byte[] dummyBody = new byte[0];

        // Unknown accessKeyId with 5 MB declared Content-Length
        SigV4Verifier.SigV4Request unknownKeySigned = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                Map.of(
                        "Host", List.of("localhost"),
                        "Content-Type", List.of("application/x-amz-json-1.0"),
                        "X-Amz-Target", List.of("AWSStepFunctions.CreateStateMachine")
                ),
                dummyBody,
                "AKIA_UNKNOWN",
                SECRET_KEY,
                "us-east-1",
                "states",
                FIXED_TIME
        );
        MockHttpServletRequest unknownReq = toMockRequest(unknownKeySigned);
        MockHttpServletResponse unknownRes = new MockHttpServletResponse();
        filter.doFilter(failOnBodyRead(unknownReq, 5L * 1024 * 1024), unknownRes, (req, res) -> {});
        assertThat(unknownRes.getStatus()).isEqualTo(403);
        assertThat(objectMapper.readTree(unknownRes.getContentAsByteArray()).get("__type").asText())
                .isEqualTo("UnrecognizedClientException");

        // Expired timestamp with 5 MB declared Content-Length
        SigV4Verifier.SigV4Request expiredSigned = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                Map.of(
                        "Host", List.of("localhost"),
                        "Content-Type", List.of("application/x-amz-json-1.0"),
                        "X-Amz-Target", List.of("AWSStepFunctions.CreateStateMachine")
                ),
                dummyBody,
                ACCESS_KEY,
                SECRET_KEY,
                "us-east-1",
                "states",
                FIXED_TIME.minusSeconds(600)
        );
        MockHttpServletRequest expiredReq = toMockRequest(expiredSigned);
        MockHttpServletResponse expiredRes = new MockHttpServletResponse();
        filter.doFilter(failOnBodyRead(expiredReq, 5L * 1024 * 1024), expiredRes, (req, res) -> {});
        assertThat(expiredRes.getStatus()).isEqualTo(403);
        assertThat(objectMapper.readTree(expiredRes.getContentAsByteArray()).get("__type").asText())
                .isEqualTo("InvalidSignatureException");
    }

    @Test
    void sigv4AndDevBypassRejectDeclaredOversizeContentLengthWith413BeforeReadingStream() throws Exception {
        long oversizeLength = BoundedCachedBodyRequestWrapper.DEFAULT_MAX_BODY_BYTES + 1L;

        // Signed request in SIGV4 mode with declared Content-Length > 1 MB
        SigV4AuthFilter sigv4Filter = buildFilter(AuthMode.SIGV4);
        Map<String, List<String>> baseHeaders = new LinkedHashMap<>();
        baseHeaders.put("Host", List.of("localhost"));
        baseHeaders.put("Content-Type", List.of("application/x-amz-json-1.0"));
        baseHeaders.put("X-Amz-Target", List.of("AWSStepFunctions.CreateStateMachine"));
        SigV4Verifier.SigV4Request signed = SigV4TestSigner.signRequest(
                "POST", "/", null, baseHeaders, new byte[0],
                ACCESS_KEY, SECRET_KEY, "us-east-1", "states", FIXED_TIME
        );
        MockHttpServletRequest sigv4Req = toMockRequest(signed);
        MockHttpServletResponse sigv4Res = new MockHttpServletResponse();
        sigv4Filter.doFilter(failOnBodyRead(sigv4Req, oversizeLength), sigv4Res, (req, res) -> {});
        assertThat(sigv4Res.getStatus()).isEqualTo(413);
        assertThat(objectMapper.readTree(sigv4Res.getContentAsByteArray()).get("__type").asText())
                .isEqualTo("ValidationException");

        // DEV_BYPASS mode with declared Content-Length > 1 MB
        SigV4AuthFilter devBypassFilter = buildFilter(AuthMode.DEV_BYPASS);
        MockHttpServletRequest devReq = new MockHttpServletRequest("POST", "/");
        MockHttpServletResponse devRes = new MockHttpServletResponse();
        devBypassFilter.doFilter(failOnBodyRead(devReq, oversizeLength), devRes, (req, res) -> {});
        assertThat(devRes.getStatus()).isEqualTo(413);
        assertThat(devRes.getHeader("x-amzn-RequestId")).isNotBlank();
        assertThat(objectMapper.readTree(devRes.getContentAsByteArray()).get("__type").asText())
                .isEqualTo("ValidationException");
    }

    private SigV4AuthFilter buildFilter(AuthMode mode) {
        StatehelmAuthProperties props = new StatehelmAuthProperties(
                mode,
                "us-east-1",
                "states",
                300L,
                Map.of(ACCESS_KEY, SECRET_KEY),
                BoundedCachedBodyRequestWrapper.DEFAULT_MAX_BODY_BYTES
        );
        SigV4Verifier verifier = new SigV4Verifier(props, Clock.fixed(FIXED_TIME, ZoneOffset.UTC));
        return new SigV4AuthFilter(props, verifier, objectMapper);
    }

    private static MockHttpServletRequest toMockRequest(SigV4Verifier.SigV4Request signed) {
        MockHttpServletRequest req = new MockHttpServletRequest(signed.method(), signed.rawPath());
        signed.headers().forEach((name, values) -> values.forEach(v -> req.addHeader(name, v)));
        return req;
    }

    private static HttpServletRequest failOnBodyRead(HttpServletRequest delegate, long declaredContentLength) {
        return new HttpServletRequestWrapper(delegate) {
            @Override
            public long getContentLengthLong() {
                return declaredContentLength;
            }

            @Override
            public int getContentLength() {
                return declaredContentLength > Integer.MAX_VALUE ? -1 : (int) declaredContentLength;
            }

            @Override
            public ServletInputStream getInputStream() {
                throw new AssertionError("getInputStream() must not be called before pre-auth/content-length checks");
            }

            @Override
            public BufferedReader getReader() {
                throw new AssertionError("getReader() must not be called before pre-auth/content-length checks");
            }
        };
    }
}
