package dev.statehelm.api;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Clean-room verifier for AWS Signature Version 4 ({@code AWS4-HMAC-SHA256}) HTTP requests.
 */
@Component
public class SigV4Verifier {

    public static final String ALGORITHM = "AWS4-HMAC-SHA256";
    public static final String TERMINATOR = "aws4_request";
    public static final String AUTHORIZATION_HEADER = "Authorization";
    public static final String X_AMZ_DATE_HEADER = "X-Amz-Date";
    public static final String DATE_HEADER = "Date";
    public static final String X_AMZ_CONTENT_SHA256_HEADER = "X-Amz-Content-Sha256";

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String SECRET_PREFIX = "AWS4";
    private static final char[] UPPER_HEX = "0123456789ABCDEF".toCharArray();
    private static final DateTimeFormatter AMZ_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final StatehelmAuthProperties properties;
    private final Clock clock;

    public SigV4Verifier(StatehelmAuthProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Immutable representation of an incoming HTTP request to verify with SigV4.
     *
     * @param method HTTP method (e.g. {@code POST})
     * @param rawPath raw URI path (e.g. {@code /})
     * @param rawQueryString raw URI query string without leading {@code ?}, or {@code null}
     * @param headers multi-value HTTP request headers
     * @param body raw request body bytes (empty array if none)
     */
    public record SigV4Request(
            String method,
            String rawPath,
            String rawQueryString,
            Map<String, List<String>> headers,
            byte[] body
    ) {
        public SigV4Request {
            Objects.requireNonNull(method, "method must not be null");
            rawPath = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
            headers = normalizeHeaderMap(headers);
            body = body == null ? new byte[0] : body.clone();
        }

        /**
         * Looks up the first value of a header case-insensitively, or {@code null} if absent.
         */
        public String firstHeader(String name) {
            return SigV4Verifier.firstHeader(headers, name);
        }

        static Map<String, List<String>> normalizeHeaderMap(Map<String, List<String>> rawHeaders) {
            if (rawHeaders == null || rawHeaders.isEmpty()) {
                return Map.of();
            }
            Map<String, List<String>> normalized = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> entry : rawHeaders.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                String lowerKey = entry.getKey().trim().toLowerCase(Locale.ROOT);
                normalized.computeIfAbsent(lowerKey, ignored -> new ArrayList<>()).addAll(entry.getValue());
            }
            Map<String, List<String>> immutable = new LinkedHashMap<>(normalized.size());
            for (Map.Entry<String, List<String>> entry : normalized.entrySet()) {
                immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            return Map.copyOf(immutable);
        }
    }

    /**
     * Pre-authenticated header context produced by {@link #verifyHeaders} prior to reading the request body.
     */
    record VerifiedPreamble(
            String method,
            String rawPath,
            String rawQueryString,
            Map<String, List<String>> headers,
            ParsedAuthorization auth,
            String secretAccessKey,
            RequestTimestamp timestamp
    ) {
    }

    /**
     * Verifies the AWS SigV4 signature on {@code request}, throwing {@link AwsStepFunctionsException}
     * if missing, unrecognized, expired/future-skewed, or cryptographically invalid.
     */
    public void verify(SigV4Request request) {
        Objects.requireNonNull(request, "request must not be null");
        VerifiedPreamble preamble = verifyHeaders(
                request.method(),
                request.rawPath(),
                request.rawQueryString(),
                request.headers()
        );
        verifyPayloadAndSignature(preamble, request.body);
    }

    /**
     * Phase 1 (pre-body): Validates the {@code Authorization} header, credential scope, access key ID,
     * clock skew, and required signed headers BEFORE reading any bytes from the request body stream.
     */
    VerifiedPreamble verifyHeaders(
            String method,
            String rawPath,
            String rawQueryString,
            Map<String, List<String>> rawHeaders
    ) {
        Objects.requireNonNull(method, "method must not be null");
        String normalizedPath = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        Map<String, List<String>> headers = SigV4Request.normalizeHeaderMap(rawHeaders);

        String authHeader = firstHeader(headers, AUTHORIZATION_HEADER);
        if (authHeader == null || authHeader.isBlank()) {
            throw AwsStepFunctionsException.missingAuthenticationToken("Missing Authorization header");
        }

        ParsedAuthorization auth = parseAuthorizationHeader(authHeader);
        String secretAccessKey = lookupSecretKey(auth.accessKeyId());
        if (secretAccessKey == null) {
            throw AwsStepFunctionsException.unrecognizedClient(
                    "The security token included in the request is invalid"
            );
        }

        validateScope(auth);
        RequestTimestamp timestamp = resolveAndValidateTimestamp(headers, auth.dateStamp());
        validateSignedHeadersList(method, normalizedPath, headers, auth.signedHeaders());

        return new VerifiedPreamble(
                method,
                normalizedPath,
                rawQueryString,
                headers,
                auth,
                secretAccessKey,
                timestamp
        );
    }

    /**
     * Phase 2 (post-body): Computes the SHA-256 payload digest and verifies the cryptographic HMAC-SHA256 signature.
     */
    void verifyPayloadAndSignature(VerifiedPreamble preamble, byte[] body) {
        Objects.requireNonNull(preamble, "preamble must not be null");
        byte[] safeBody = body == null ? new byte[0] : body;

        String payloadHash = sha256Hex(safeBody);
        validateContentSha256Header(preamble.headers(), payloadHash);

        ParsedAuthorization auth = preamble.auth();
        String canonicalRequest = buildCanonicalRequest(
                preamble.method(),
                preamble.rawPath(),
                preamble.rawQueryString(),
                preamble.headers(),
                auth.signedHeaders(),
                payloadHash
        );
        String credentialScope = auth.dateStamp() + "/" + auth.region() + "/" + auth.service() + "/" + TERMINATOR;
        String stringToSign = ALGORITHM + "\n"
                + preamble.timestamp().amzFormatted() + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = deriveSigningKey(preamble.secretAccessKey(), auth.dateStamp(), auth.region(), auth.service());
        byte[] expectedMac = hmacSha256(signingKey, stringToSign);

        if (!MessageDigest.isEqual(expectedMac, auth.signatureBytes())) {
            throw AwsStepFunctionsException.invalidSignature(
                    "The request signature we calculated does not match the signature you provided"
            );
        }
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return (values == null || values.isEmpty()) ? null : values.getFirst();
    }

    private String lookupSecretKey(String accessKeyId) {
        String exact = properties.credentials().get(accessKeyId);
        if (exact != null) {
            return exact;
        }
        return properties.credentials().get(accessKeyId.toLowerCase(Locale.ROOT));
    }

    private void validateScope(ParsedAuthorization auth) {
        if (!properties.region().equals(auth.region())) {
            throw AwsStepFunctionsException.invalidSignature(
                    "Credential region '" + auth.region() + "' does not match expected region '" + properties.region() + "'"
            );
        }
        if (!properties.service().equals(auth.service())) {
            throw AwsStepFunctionsException.invalidSignature(
                    "Credential service '" + auth.service() + "' does not match expected service '" + properties.service() + "'"
            );
        }
        if (!TERMINATOR.equals(auth.terminator())) {
            throw AwsStepFunctionsException.invalidSignature("Invalid credential terminator");
        }
    }

    private RequestTimestamp resolveAndValidateTimestamp(Map<String, List<String>> headers, String credentialDateStamp) {
        String amzDate = firstHeader(headers, X_AMZ_DATE_HEADER);
        Instant parsedInstant;
        String amzFormatted;

        if (amzDate != null && !amzDate.isBlank()) {
            parsedInstant = parseAmzDate(amzDate.trim());
            amzFormatted = amzDate.trim();
        } else {
            String dateHeader = firstHeader(headers, DATE_HEADER);
            if (dateHeader == null || dateHeader.isBlank()) {
                throw AwsStepFunctionsException.invalidSignature("Missing X-Amz-Date or Date header");
            }
            parsedInstant = parseFallbackDate(dateHeader.trim());
            amzFormatted = AMZ_DATE_FORMATTER.format(parsedInstant);
        }

        String actualDateStamp = DATE_STAMP_FORMATTER.format(parsedInstant);
        if (!actualDateStamp.equals(credentialDateStamp)) {
            throw AwsStepFunctionsException.invalidSignature("Credential date does not match request timestamp");
        }

        Duration skew = Duration.between(clock.instant(), parsedInstant).abs();
        if (skew.compareTo(Duration.ofSeconds(properties.maxClockSkewSeconds())) > 0) {
            throw AwsStepFunctionsException.invalidSignature("Request timestamp exceeds maximum allowed clock skew");
        }

        return new RequestTimestamp(parsedInstant, amzFormatted);
    }

    private static Instant parseAmzDate(String value) {
        try {
            return Instant.from(AMZ_DATE_FORMATTER.parse(value));
        } catch (DateTimeParseException ex) {
            throw AwsStepFunctionsException.invalidSignature("Invalid X-Amz-Date header format");
        }
    }

    private static Instant parseFallbackDate(String value) {
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException ignored) {
            return parseAmzDate(value);
        }
    }

    private static void validateSignedHeadersList(
            String method,
            String rawPath,
            Map<String, List<String>> headers,
            List<String> signedHeaders
    ) {
        if (!signedHeaders.contains("host")) {
            throw AwsStepFunctionsException.invalidSignature("SignedHeaders must include 'host'");
        }
        if (firstHeader(headers, X_AMZ_DATE_HEADER) != null) {
            if (!signedHeaders.contains("x-amz-date")) {
                throw AwsStepFunctionsException.invalidSignature("SignedHeaders must include 'x-amz-date' when present");
            }
        } else if (firstHeader(headers, DATE_HEADER) != null && !signedHeaders.contains("date")) {
            throw AwsStepFunctionsException.invalidSignature("SignedHeaders must include 'date' when used for signing");
        }

        boolean isRpcPost = "POST".equalsIgnoreCase(method.trim()) && !rawPath.startsWith("/api/");
        if (isRpcPost) {
            if (!signedHeaders.contains("x-amz-target")) {
                throw AwsStepFunctionsException.invalidSignature(
                        "SignedHeaders must include 'x-amz-target' for Step Functions RPC requests"
                );
            }
            if (!signedHeaders.contains("content-type")) {
                throw AwsStepFunctionsException.invalidSignature(
                        "SignedHeaders must include 'content-type' for Step Functions RPC requests"
                );
            }
        } else if (firstHeader(headers, AwsJsonProtocol.TARGET_HEADER) != null && !signedHeaders.contains("x-amz-target")) {
            throw AwsStepFunctionsException.invalidSignature("SignedHeaders must include 'x-amz-target' when present");
        }

        for (int i = 0; i < signedHeaders.size(); i++) {
            String header = signedHeaders.get(i);
            if (i > 0 && signedHeaders.get(i - 1).compareTo(header) >= 0) {
                throw AwsStepFunctionsException.invalidSignature("SignedHeaders must be sorted and unique");
            }
            if (!headers.containsKey(header)) {
                throw AwsStepFunctionsException.invalidSignature("Missing signed header in request: " + header);
            }
        }
    }

    private static void validateContentSha256Header(Map<String, List<String>> headers, String computedPayloadHash) {
        String headerHash = firstHeader(headers, X_AMZ_CONTENT_SHA256_HEADER);
        if (headerHash == null || headerHash.isBlank()) {
            return;
        }
        byte[] expectedBytes = computedPayloadHash.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = headerHash.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw AwsStepFunctionsException.invalidSignature("X-Amz-Content-Sha256 does not match payload hash");
        }
    }

    static String buildCanonicalRequest(SigV4Request request, List<String> signedHeaders, String payloadHash) {
        return buildCanonicalRequest(
                request.method(),
                request.rawPath(),
                request.rawQueryString(),
                request.headers(),
                signedHeaders,
                payloadHash
        );
    }

    static String buildCanonicalRequest(
            String method,
            String rawPath,
            String rawQueryString,
            Map<String, List<String>> headers,
            List<String> signedHeaders,
            String payloadHash
    ) {
        String upperMethod = method.trim().toUpperCase(Locale.ROOT);
        String canonicalUri = canonicalizeUri(rawPath);
        String canonicalQuery = canonicalizeQueryString(rawQueryString);
        String canonicalHeaders = canonicalizeHeaders(headers, signedHeaders);
        String signedHeadersLine = String.join(";", signedHeaders);

        return upperMethod + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeadersLine + "\n"
                + payloadHash;
    }

    static String canonicalizeUri(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            return "/";
        }
        String path = rawPath.startsWith("/") ? rawPath : "/" + rawPath;
        String[] segments = path.split("/", -1);
        StringBuilder out = new StringBuilder(path.length() + 8);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                out.append('/');
            }
            if (!segments[i].isEmpty()) {
                out.append(rfc3986Encode(percentDecode(segments[i]), true));
            }
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    static String canonicalizeQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        String[] pairs = rawQuery.split("&");
        List<QueryParam> params = new ArrayList<>(pairs.length);
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eqIdx = pair.indexOf('=');
            String rawKey = eqIdx >= 0 ? pair.substring(0, eqIdx) : pair;
            String rawVal = eqIdx >= 0 ? pair.substring(eqIdx + 1) : "";
            String encodedKey = rfc3986Encode(percentDecode(rawKey), true);
            String encodedVal = rfc3986Encode(percentDecode(rawVal), true);
            params.add(new QueryParam(encodedKey, encodedVal));
        }
        params.sort(Comparator.comparing(QueryParam::name).thenComparing(QueryParam::value));

        StringBuilder out = new StringBuilder(rawQuery.length() + 8);
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                out.append('&');
            }
            out.append(params.get(i).name()).append('=').append(params.get(i).value());
        }
        return out.toString();
    }

    private static String canonicalizeHeaders(Map<String, List<String>> headers, List<String> signedHeaders) {
        StringBuilder out = new StringBuilder();
        for (String headerName : signedHeaders) {
            List<String> values = headers.get(headerName);
            List<String> normalizedValues = new ArrayList<>(values.size());
            for (String val : values) {
                normalizedValues.add(collapseSpaces(val == null ? "" : val.trim()));
            }
            out.append(headerName)
                    .append(':')
                    .append(String.join(",", normalizedValues))
                    .append('\n');
        }
        return out.toString();
    }

    private static String collapseSpaces(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        boolean previousWasSpace = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == ' ' || c == '\t') {
                if (!previousWasSpace) {
                    sb.append(' ');
                    previousWasSpace = true;
                }
            } else {
                sb.append(c);
                previousWasSpace = false;
            }
        }
        return sb.toString();
    }

    static String rfc3986Encode(String value, boolean encodeSlash) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(utf8.length * 2);
        for (byte b : utf8) {
            int c = b & 0xFF;
            if (isUnreserved(c) || (c == '/' && !encodeSlash)) {
                sb.append((char) c);
            } else {
                sb.append('%')
                        .append(UPPER_HEX[c >>> 4])
                        .append(UPPER_HEX[c & 0x0F]);
            }
        }
        return sb.toString();
    }

    private static boolean isUnreserved(int c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '-'
                || c == '_'
                || c == '.'
                || c == '~';
    }

    private static String percentDecode(String input) {
        if (input.indexOf('%') < 0) {
            return input;
        }
        byte[] raw = input.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                int hi = Character.digit((char) raw[i + 1], 16);
                int lo = Character.digit((char) raw[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            out.write(raw[i]);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static ParsedAuthorization parseAuthorizationHeader(String header) {
        String trimmed = header.trim();
        if (!trimmed.startsWith(ALGORITHM)
                || trimmed.length() <= ALGORITHM.length()
                || !Character.isWhitespace(trimmed.charAt(ALGORITHM.length()))) {
            throw AwsStepFunctionsException.missingAuthenticationToken("Unsupported or malformed Authorization scheme");
        }

        String paramsPart = trimmed.substring(ALGORITHM.length()).trim();
        String[] parts = paramsPart.split(",");
        Map<String, String> params = new LinkedHashMap<>();
        for (String part : parts) {
            String item = part.trim();
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1) {
                throw AwsStepFunctionsException.missingAuthenticationToken("Malformed Authorization header parameter");
            }
            String key = item.substring(0, eq).trim();
            String val = item.substring(eq + 1).trim();
            if (params.put(key, val) != null) {
                throw AwsStepFunctionsException.missingAuthenticationToken("Duplicate Authorization parameter: " + key);
            }
        }

        String credential = params.get("Credential");
        String signedHeadersStr = params.get("SignedHeaders");
        String signatureHex = params.get("Signature");
        if (credential == null || signedHeadersStr == null || signatureHex == null || params.size() != 3) {
            throw AwsStepFunctionsException.missingAuthenticationToken(
                    "Authorization header must contain Credential, SignedHeaders, and Signature"
            );
        }

        String[] scopeParts = credential.split("/", -1);
        if (scopeParts.length != 5 || scopeParts[0].isEmpty() || !isEightAsciiDigits(scopeParts[1])) {
            throw AwsStepFunctionsException.invalidSignature("Malformed Credential scope in Authorization header");
        }

        String[] headerNames = signedHeadersStr.split(";", -1);
        List<String> signedHeaders = new ArrayList<>(headerNames.length);
        for (String h : headerNames) {
            if (h.isEmpty() || !h.equals(h.toLowerCase(Locale.ROOT))) {
                throw AwsStepFunctionsException.invalidSignature("Invalid header name in SignedHeaders");
            }
            signedHeaders.add(h);
        }

        byte[] signatureBytes = decodeHexSignature(signatureHex);
        return new ParsedAuthorization(
                scopeParts[0],
                scopeParts[1],
                scopeParts[2],
                scopeParts[3],
                scopeParts[4],
                List.copyOf(signedHeaders),
                signatureBytes
        );
    }

    private static boolean isEightAsciiDigits(String value) {
        if (value == null || value.length() != 8) {
            return false;
        }
        for (int i = 0; i < 8; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static byte[] decodeHexSignature(String signatureHex) {
        if (signatureHex.length() != 64) {
            throw AwsStepFunctionsException.invalidSignature("Signature must be a 64-character hex string");
        }
        try {
            return HexFormat.of().parseHex(signatureHex);
        } catch (IllegalArgumentException ex) {
            throw AwsStepFunctionsException.invalidSignature("Signature contains non-hexadecimal characters");
        }
    }

    static byte[] deriveSigningKey(String secretAccessKey, String dateStamp, String region, String service) {
        byte[] kSecret = (SECRET_PREFIX + secretAccessKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, TERMINATOR);
    }

    static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HmacSHA256", ex);
        }
    }

    static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record QueryParam(String name, String value) {
    }

    record RequestTimestamp(Instant instant, String amzFormatted) {
    }

    record ParsedAuthorization(
            String accessKeyId,
            String dateStamp,
            String region,
            String service,
            String terminator,
            List<String> signedHeaders,
            byte[] signatureBytes
    ) {
    }
}
