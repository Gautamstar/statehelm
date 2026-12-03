package dev.statehelm.api.store;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/** Opaque keyset pagination token carrying a timestamp and an ARN. */
public record PageToken(Instant timestamp, String arn) {

    public String encode() {
        String raw = timestamp.toString() + "|" + arn;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Decodes a token, or returns null when {@code token} is null. */
    public static PageToken decode(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            int sep = raw.indexOf('|');
            return new PageToken(Instant.parse(raw.substring(0, sep)), raw.substring(sep + 1));
        } catch (RuntimeException ex) {
            throw AwsStepFunctionsException.invalidToken("Invalid Token: 'Invalid token'");
        }
    }

    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MAX_PAGE_SIZE = 1000;

    /** Clamps a client supplied maxResults (0 or absent means the default) to the AWS range. */
    public static int pageSize(int requested) {
        return requested <= 0 ? DEFAULT_PAGE_SIZE : Math.min(requested, MAX_PAGE_SIZE);
    }
}
