package com.flashsale.common;

import io.micrometer.core.instrument.Metrics;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Gives every error the same body, including the ones Spring raises itself. */
@RestControllerAdvice
class ApiErrorHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiErrorHandler.class);
    private static final String INVALID_REQUEST = "invalid_request";

    @ExceptionHandler
    ResponseEntity<ApiError> handle(ApiException e) {
        var response = ResponseEntity.status(e.status());
        if (e.status() == HttpStatus.SERVICE_UNAVAILABLE) {
            response.header(HttpHeaders.RETRY_AFTER, "1");
        }
        return response.body(ApiError.of(e.code(), e.getMessage()));
    }

    @ExceptionHandler
    ResponseEntity<ApiError> handle(BusyException e) {
        Metrics.counter("flashsale.refused", "reason", e.code()).increment();
        return ResponseEntity.status(e.status())
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds()))
                .body(new ApiError(e.code(), e.getMessage(), CorrelationId.current(), e.position()));
    }

    @ExceptionHandler
    ResponseEntity<ApiError> handle(Exception e) {
        if (EventErrors.isOutage(e)) {
            // The database is down or has no free connection. That passes, so tell the caller to try again.
            log.warn("The database is not available: {}", e.toString());
            return handle(ApiException.unavailable("The database"));
        }
        log.error("Unexpected failure", e);
        return ResponseEntity.internalServerError()
                .body(ApiError.of("internal_error",
                        "Something went wrong. Quote the correlation ID when reporting it"));
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        var problems = e.getBindingResult().getFieldErrors().stream()
                .map(field -> snakeCase(field.getField()) + " " + field.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        return badRequest(problems);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException e,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        var problems = e.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> result.getMethodParameter().getParameterName() + " " + error.getDefaultMessage()))
                .collect(Collectors.joining("; "));
        return badRequest(problems);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException e,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return badRequest("The body is missing, is not valid JSON or has a field of the wrong type");
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception e, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        if (status.is5xxServerError()) {
            log.error("Request failed", e);
        }
        var known = HttpStatus.resolve(status.value());
        var code = known == HttpStatus.BAD_REQUEST ? INVALID_REQUEST
                : known != null ? known.name().toLowerCase() : "error";
        var message = known != null ? known.getReasonPhrase() : "Request failed";
        return ResponseEntity.status(status).headers(headers).body(ApiError.of(code, message));
    }

    private static ResponseEntity<Object> badRequest(String message) {
        return ResponseEntity.badRequest().body(ApiError.of(INVALID_REQUEST, message));
    }

    private static String snakeCase(String name) {
        return name.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
    }
}
