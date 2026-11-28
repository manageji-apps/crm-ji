package com.crmji.shared;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    public static ResponseEntity<Map<String, Object>> body(int status, String code, String message, List<Map<String, String>> details) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("timestamp", Instant.now().toString());
        b.put("status", status); b.put("code", code); b.put("message", message);
        b.put("details", details == null ? List.of() : details);
        b.put("correlationId", CorrelationIdFilter.current());
        return ResponseEntity.status(status).body(b);
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, Object>> api(ApiException e) { return body(e.status, e.code, e.getMessage(), e.details); }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, Object>> invalid(MethodArgumentNotValidException e) {
        List<Map<String, String>> d = new ArrayList<>();
        e.getBindingResult().getFieldErrors().forEach(f -> d.add(Map.of("field", f.getField(), "message", String.valueOf(f.getDefaultMessage()))));
        return body(422, "VALIDATION_FAILED", "Validation failed", d);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class})
    ResponseEntity<Map<String, Object>> unreadable(Exception e) { return body(400, "BAD_REQUEST", "Malformed request", null); }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Map<String, Object>> denied(AccessDeniedException e) { throw e; } // handled by the security layer, which audits it

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<Map<String, Object>> dup(DuplicateKeyException e) { return body(409, "DUPLICATE", "A record with the same unique value already exists", null); }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<Map<String, Object>> integrity(DataIntegrityViolationException e) {
        String m = String.valueOf(e.getMostSpecificCause().getMessage());
        if (m.contains("foreign key")) return body(422, "INVALID_REFERENCE", "A referenced record does not exist", null);
        if (m.contains("check constraint")) return body(422, "VALIDATION_FAILED", "A value is outside the allowed range", null);
        if (m.contains("unique constraint")) return body(409, "DUPLICATE", "A record with the same unique value already exists", null);
        log.warn("integrity violation: {}", m);
        return body(409, "CONFLICT", "The change conflicts with existing data", null);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Map<String, Object>> tooBig(Exception e) { return body(413, "FILE_TOO_LARGE", "File is larger than the allowed size", null); }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Map<String, Object>> method(Exception e) { return body(405, "METHOD_NOT_ALLOWED", "Method not allowed", null); }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Map<String, Object>> noRes(Exception e) { return body(404, "NOT_FOUND", "Resource not found", null); }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> other(Exception e) throws Exception {
        if (e instanceof org.springframework.security.core.AuthenticationException) throw e;
        log.error("unhandled error", e);
        return body(500, "INTERNAL_ERROR", "Unexpected error", null);
    }
}
