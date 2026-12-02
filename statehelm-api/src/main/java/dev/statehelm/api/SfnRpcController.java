package dev.statehelm.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;
import dev.statehelm.core.error.AwsStepFunctionsException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP entrypoint exposing the 14 AWS Step Functions JSON 1.0 RPC actions on {@code POST /}.
 */
@RestController
public class SfnRpcController {

    private final SfnRpcHandler rpcHandler;
    private final ObjectMapper objectMapper;

    public SfnRpcController(SfnRpcHandler rpcHandler, ObjectMapper objectMapper) {
        this.rpcHandler = rpcHandler;
        this.objectMapper = objectMapper;
    }

    /**
     * Dispatches an incoming {@code application/x-amz-json-1.0} RPC call based on {@code X-Amz-Target}.
     */
    @PostMapping(
            path = "/",
            consumes = AwsJsonProtocol.MEDIA_TYPE_VALUE,
            produces = AwsJsonProtocol.MEDIA_TYPE_VALUE
    )
    public ResponseEntity<byte[]> invokeRpc(
            HttpServletRequest servletRequest,
            @RequestHeader(name = AwsJsonProtocol.TARGET_HEADER, required = false) String targetHeader,
            @RequestBody(required = false) byte[] rawBody
    ) throws IOException {
        String requestId = AwsJsonProtocol.resolveRequestId(servletRequest);

        if (targetHeader == null || targetHeader.isBlank()) {
            throw AwsStepFunctionsException.unknownOperation("Missing X-Amz-Target header");
        }

        SfnAction action = SfnAction.fromTargetHeader(targetHeader.trim())
                .orElseThrow(() -> AwsStepFunctionsException.unknownOperation(
                        "Unknown operation in X-Amz-Target: " + targetHeader
                ));

        JsonNode requestJson = parseRequestBody(rawBody);
        JsonNode responseJson = rpcHandler.handle(action, requestJson);
        JsonNode safeResponse = responseJson == null ? objectMapper.createObjectNode() : responseJson;
        byte[] payload = objectMapper.writeValueAsBytes(safeResponse);

        return ResponseEntity.ok()
                .header(AwsJsonProtocol.REQUEST_ID_HEADER, requestId)
                .contentType(AwsJsonProtocol.MEDIA_TYPE)
                .body(payload);
    }

    private JsonNode parseRequestBody(byte[] rawBody) {
        if (rawBody == null || isBlankUtf8Whitespace(rawBody)) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode parsed = objectMapper.readTree(rawBody);
            if (parsed == null || parsed.isMissingNode()) {
                return objectMapper.createObjectNode();
            }
            if (!parsed.isObject()) {
                throw AwsStepFunctionsException.validationException("Malformed JSON request body");
            }
            return parsed;
        } catch (IOException ex) {
            throw AwsStepFunctionsException.validationException("Malformed JSON request body");
        }
    }

    private static boolean isBlankUtf8Whitespace(byte[] bytes) {
        for (byte b : bytes) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return false;
            }
        }
        return true;
    }
}
