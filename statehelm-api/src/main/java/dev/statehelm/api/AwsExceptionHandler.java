package dev.statehelm.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.error.AwsStepFunctionsException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Translates domain and Spring MVC exceptions into AWS Step Functions JSON 1.0 error payloads.
 */
@RestControllerAdvice
public class AwsExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(AwsExceptionHandler.class);

    private final ObjectMapper objectMapper;

    public AwsExceptionHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @ExceptionHandler(AwsStepFunctionsException.class)
    public ResponseEntity<byte[]> handleAwsException(
            AwsStepFunctionsException ex,
            HttpServletRequest request
    ) throws IOException {
        return buildErrorResponse(request, ex.getHttpStatus(), ex.getErrorType(), ex.getMessage());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<byte[]> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request
    ) throws IOException {
        return buildErrorResponse(
                request,
                HttpStatus.UNSUPPORTED_MEDIA_TYPE.value(),
                "ValidationException",
                "Unsupported Content-Type; expected " + AwsJsonProtocol.MEDIA_TYPE_VALUE
        );
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<byte[]> handleNotAcceptable(
            HttpMediaTypeNotAcceptableException ex,
            HttpServletRequest request
    ) throws IOException {
        return buildErrorResponse(
                request,
                HttpStatus.NOT_ACCEPTABLE.value(),
                "ValidationException",
                ex.getMessage()
        );
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<byte[]> handleUnreadableMessage(
            HttpMessageNotReadableException ex,
            HttpServletRequest request
    ) throws IOException {
        return buildErrorResponse(
                request,
                HttpStatus.BAD_REQUEST.value(),
                "ValidationException",
                "Malformed JSON request body"
        );
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<byte[]> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request
    ) throws IOException {
        return buildErrorResponse(
                request,
                HttpStatus.METHOD_NOT_ALLOWED.value(),
                "UnknownOperationException",
                ex.getMessage()
        );
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<byte[]> handleNoResourceFound(
            Exception ex,
            HttpServletRequest request
    ) throws IOException {
        return buildErrorResponse(
                request,
                HttpStatus.NOT_FOUND.value(),
                "UnknownOperationException",
                ex.getMessage()
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<byte[]> handleUnexpectedException(
            Exception ex,
            HttpServletRequest request
    ) throws IOException {
        String requestId = AwsJsonProtocol.resolveRequestId(request);
        log.error("Unhandled exception processing request {}", requestId, ex);
        return buildErrorResponse(
                request,
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                "InternalFailure",
                "Internal server error"
        );
    }

    private ResponseEntity<byte[]> buildErrorResponse(
            HttpServletRequest request,
            int httpStatus,
            String errorType,
            String message
    ) throws IOException {
        byte[] payload = AwsJsonProtocol.serializeError(objectMapper, errorType, message);
        return ResponseEntity.status(httpStatus)
                .header(AwsJsonProtocol.REQUEST_ID_HEADER, AwsJsonProtocol.resolveRequestId(request))
                .contentType(AwsJsonProtocol.MEDIA_TYPE)
                .body(payload);
    }
}
