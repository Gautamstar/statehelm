package dev.statehelm.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.http.MediaType;

/**
 * Shared protocol constants and error serialization utilities for AWS Step Functions JSON 1.0 RPC.
 */
public final class AwsJsonProtocol {

    public static final String MEDIA_TYPE_VALUE = "application/x-amz-json-1.0";
    public static final MediaType MEDIA_TYPE = MediaType.valueOf(MEDIA_TYPE_VALUE);
    public static final String TARGET_HEADER = "X-Amz-Target";
    public static final String REQUEST_ID_HEADER = "x-amzn-RequestId";
    public static final String REQUEST_ID_ATTRIBUTE = "dev.statehelm.api.requestId";

    private AwsJsonProtocol() {
    }

    /**
     * Returns the request's correlated UUID {@code x-amzn-RequestId}, generating and storing one if absent.
     */
    public static String resolveRequestId(HttpServletRequest request) {
        if (request == null) {
            return UUID.randomUUID().toString();
        }
        Object existing = request.getAttribute(REQUEST_ID_ATTRIBUTE);
        if (existing instanceof String requestId && !requestId.isBlank()) {
            return requestId;
        }
        String generated = UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID_ATTRIBUTE, generated);
        return generated;
    }

    /**
     * Serializes an AWS JSON 1.0 error payload ({@code {"__type": ..., "message": ...}}) to UTF-8 bytes.
     */
    public static byte[] serializeError(ObjectMapper objectMapper, String errorType, String message) throws IOException {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("__type", errorType);
        body.put("message", message == null ? "" : message);
        return objectMapper.writeValueAsBytes(body);
    }

    /**
     * Writes an AWS JSON 1.0 error response directly to a servlet response.
     */
    public static void writeServletError(
            HttpServletRequest request,
            HttpServletResponse response,
            ObjectMapper objectMapper,
            int httpStatus,
            String errorType,
            String message
    ) throws IOException {
        byte[] payload = serializeError(objectMapper, errorType, message);
        response.setStatus(httpStatus);
        response.setHeader(REQUEST_ID_HEADER, resolveRequestId(request));
        response.setContentType(MEDIA_TYPE_VALUE);
        response.setContentLength(payload.length);
        response.getOutputStream().write(payload);
    }
}
