package dev.statehelm.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Test helper that signs HTTP requests using AWS Signature Version 4 ({@code AWS4-HMAC-SHA256}).
 */
final class SigV4TestSigner {

    private static final DateTimeFormatter AMZ_DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT).withZone(ZoneOffset.UTC);

    private SigV4TestSigner() {
    }

    static SigV4Verifier.SigV4Request signRequest(
            String method,
            String rawPath,
            String rawQueryString,
            Map<String, List<String>> baseHeaders,
            byte[] body,
            String accessKeyId,
            String secretAccessKey,
            String region,
            String service,
            Instant timestamp
    ) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (baseHeaders != null) {
            baseHeaders.forEach((k, v) -> headers.put(k, new ArrayList<>(v)));
        }

        String amzDate = AMZ_DATE_FORMAT.format(timestamp);
        String dateStamp = DATE_STAMP_FORMAT.format(timestamp);
        boolean hasAmzDate = headers.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("X-Amz-Date"));
        boolean hasDate = headers.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("Date"));
        if (!hasAmzDate && !hasDate) {
            headers.put("X-Amz-Date", List.of(amzDate));
        }

        TreeMap<String, List<String>> sortedLowerHeaders = new TreeMap<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            sortedLowerHeaders.computeIfAbsent(
                    entry.getKey().trim().toLowerCase(Locale.ROOT),
                    ignored -> new ArrayList<>()
            ).addAll(entry.getValue());
        }

        List<String> signedHeaders = new ArrayList<>(sortedLowerHeaders.keySet());
        Collections.sort(signedHeaders);

        StringBuilder canonicalHeaders = new StringBuilder();
        for (String h : signedHeaders) {
            List<String> trimmed = sortedLowerHeaders.get(h).stream()
                    .map(v -> v.trim().replaceAll("[ \\t]+", " "))
                    .toList();
            canonicalHeaders.append(h).append(':').append(String.join(",", trimmed)).append('\n');
        }

        String payloadHash = SigV4Verifier.sha256Hex(body == null ? new byte[0] : body);
        String canonicalRequest = method.toUpperCase(Locale.ROOT) + "\n"
                + SigV4Verifier.canonicalizeUri(rawPath) + "\n"
                + SigV4Verifier.canonicalizeQueryString(rawQueryString) + "\n"
                + canonicalHeaders + "\n"
                + String.join(";", signedHeaders) + "\n"
                + payloadHash;

        String scope = dateStamp + "/" + region + "/" + service + "/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + scope + "\n"
                + SigV4Verifier.sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = SigV4Verifier.deriveSigningKey(secretAccessKey, dateStamp, region, service);
        String signatureHex = HexFormat.of().formatHex(SigV4Verifier.hmacSha256(signingKey, stringToSign));

        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + scope
                + ", SignedHeaders=" + String.join(";", signedHeaders)
                + ", Signature=" + signatureHex;

        headers.put("Authorization", List.of(authorization));
        return new SigV4Verifier.SigV4Request(method, rawPath, rawQueryString, headers, body);
    }
}
