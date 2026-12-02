package dev.statehelm.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SigV4VerifierTest {

    private static final String ACCESS_KEY = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET_KEY = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final String REGION = "us-east-1";
    private static final String SERVICE = "states";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-01T19:30:00Z");

    private StatehelmAuthProperties properties;
    private SigV4Verifier verifier;

    @BeforeEach
    void setUp() {
        properties = new StatehelmAuthProperties(
                AuthMode.SIGV4,
                REGION,
                SERVICE,
                300L,
                Map.of(ACCESS_KEY, SECRET_KEY)
        );
        verifier = new SigV4Verifier(properties, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void validSignatureSucceedsWithHeadersQueryAndPayloadHash() {
        byte[] body = "{\"maxResults\":10}".getBytes(StandardCharsets.UTF_8);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Host", List.of("states.us-east-1.amazonaws.com"));
        headers.put("Content-Type", List.of("application/x-amz-json-1.0"));
        headers.put("X-Amz-Target", List.of("  AWSStepFunctions.ListStateMachines  "));
        headers.put("X-Amz-Content-Sha256", List.of(SigV4Verifier.sha256Hex(body)));

        SigV4Verifier.SigV4Request signed = SigV4TestSigner.signRequest(
                "POST",
                "/",
                "zParam=last&aParam=hello%20world&aParam=alpha*value",
                headers,
                body,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                FIXED_NOW
        );

        assertThatCode(() -> verifier.verify(signed)).doesNotThrowAnyException();
    }

    @Test
    void validSignatureWithRfc1123DateHeaderFallbackSucceeds() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String rfc1123Date = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC).format(FIXED_NOW);

        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Host", List.of("localhost:8080"));
        headers.put("Date", List.of(rfc1123Date));
        headers.put("X-Amz-Target", List.of("AWSStepFunctions.ListStateMachines"));

        SigV4Verifier.SigV4Request signed = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                headers,
                body,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                FIXED_NOW
        );

        assertThatCode(() -> verifier.verify(signed)).doesNotThrowAnyException();
    }

    @Test
    void wrongSecretKeyFailsWithInvalidSignatureException() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        SigV4Verifier.SigV4Request signedWithWrongSecret = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                body,
                ACCESS_KEY,
                "wrong-secret-access-key-value",
                REGION,
                SERVICE,
                FIXED_NOW
        );

        assertAwsError(() -> verifier.verify(signedWithWrongSecret), 403, "InvalidSignatureException");
    }

    @Test
    void unknownAccessKeyFailsWithUnrecognizedClientException() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        SigV4Verifier.SigV4Request signedWithUnknownKey = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                body,
                "AKIAUNKNOWNKEY000000",
                SECRET_KEY,
                REGION,
                SERVICE,
                FIXED_NOW
        );

        assertAwsError(() -> verifier.verify(signedWithUnknownKey), 403, "UnrecognizedClientException");
    }

    @Test
    void tamperedRequestBodyFailsWithInvalidSignatureException() {
        byte[] originalBody = "{\"name\":\"original\"}".getBytes(StandardCharsets.UTF_8);
        SigV4Verifier.SigV4Request signed = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                originalBody,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                FIXED_NOW
        );

        byte[] tamperedBody = "{\"name\":\"tampered\"}".getBytes(StandardCharsets.UTF_8);
        SigV4Verifier.SigV4Request tampered = new SigV4Verifier.SigV4Request(
                signed.method(),
                signed.rawPath(),
                signed.rawQueryString(),
                signed.headers(),
                tamperedBody
        );

        assertAwsError(() -> verifier.verify(tampered), 403, "InvalidSignatureException");
    }

    @Test
    void tamperedSignedHeaderFailsWithInvalidSignatureException() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        SigV4Verifier.SigV4Request signed = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                body,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                FIXED_NOW
        );

        Map<String, List<String>> mutatedHeaders = new LinkedHashMap<>(signed.headers());
        mutatedHeaders.put("x-amz-target", List.of("AWSStepFunctions.DeleteStateMachine"));

        SigV4Verifier.SigV4Request tampered = new SigV4Verifier.SigV4Request(
                signed.method(),
                signed.rawPath(),
                signed.rawQueryString(),
                mutatedHeaders,
                signed.body()
        );

        assertAwsError(() -> verifier.verify(tampered), 403, "InvalidSignatureException");
    }

    @Test
    void missingAuthorizationHeaderFailsWithMissingAuthenticationTokenException() {
        SigV4Verifier.SigV4Request unsigned = new SigV4Verifier.SigV4Request(
                "POST",
                "/",
                null,
                defaultHeaders(),
                "{}".getBytes(StandardCharsets.UTF_8)
        );

        assertAwsError(() -> verifier.verify(unsigned), 403, "MissingAuthenticationTokenException");
    }

    @Test
    void clockSkewBeyond300SecondsInPastAndFutureFails() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

        Instant tooOld = FIXED_NOW.minusSeconds(301);
        SigV4Verifier.SigV4Request expiredRequest = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                body,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                tooOld
        );
        assertAwsError(() -> verifier.verify(expiredRequest), 403, "InvalidSignatureException");

        Instant tooFuture = FIXED_NOW.plusSeconds(301);
        SigV4Verifier.SigV4Request futureRequest = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                body,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                tooFuture
        );
        assertAwsError(() -> verifier.verify(futureRequest), 403, "InvalidSignatureException");

        Instant exactBoundary = FIXED_NOW.minusSeconds(300);
        SigV4Verifier.SigV4Request boundaryRequest = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                body,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                exactBoundary
        );
        assertThatCode(() -> verifier.verify(boundaryRequest)).doesNotThrowAnyException();
    }

    @Test
    void mismatchedRegionOrContentSha256FailsWithInvalidSignatureException() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        SigV4Verifier.SigV4Request wrongRegion = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                defaultHeaders(),
                body,
                ACCESS_KEY,
                SECRET_KEY,
                "eu-west-1",
                SERVICE,
                FIXED_NOW
        );
        assertAwsError(() -> verifier.verify(wrongRegion), 403, "InvalidSignatureException");

        Map<String, List<String>> badHashHeaders = defaultHeaders();
        badHashHeaders.put(
                "X-Amz-Content-Sha256",
                List.of("0000000000000000000000000000000000000000000000000000000000000000")
        );
        SigV4Verifier.SigV4Request wrongHash = SigV4TestSigner.signRequest(
                "POST",
                "/",
                null,
                badHashHeaders,
                body,
                ACCESS_KEY,
                SECRET_KEY,
                REGION,
                SERVICE,
                FIXED_NOW
        );
        assertAwsError(() -> verifier.verify(wrongHash), 403, "InvalidSignatureException");
    }

    private static Map<String, List<String>> defaultHeaders() {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Host", List.of("localhost:8080"));
        headers.put("Content-Type", List.of("application/x-amz-json-1.0"));
        headers.put("X-Amz-Target", List.of("AWSStepFunctions.ListStateMachines"));
        return headers;
    }

    private static void assertAwsError(Runnable runnable, int expectedStatus, String expectedErrorType) {
        assertThatThrownBy(runnable::run)
                .isInstanceOf(AwsStepFunctionsException.class)
                .satisfies(ex -> {
                    AwsStepFunctionsException awsEx = (AwsStepFunctionsException) ex;
                    assertThat(awsEx.getHttpStatus()).isEqualTo(expectedStatus);
                    assertThat(awsEx.getErrorType()).isEqualTo(expectedErrorType);
                });
    }
}
