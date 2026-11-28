package com.crmji.shared;

import java.util.List;
import java.util.Map;

public class ApiException extends RuntimeException {
    public final int status;
    public final String code;
    public final List<Map<String, String>> details;
    public ApiException(int status, String code, String message) { this(status, code, message, List.of()); }
    public ApiException(int status, String code, String message, List<Map<String, String>> details) {
        super(message); this.status = status; this.code = code; this.details = details;
    }
    public static ApiException notFound(String what) { return new ApiException(404, "NOT_FOUND", what + " not found"); }
    public static ApiException forbidden(String msg) { return new ApiException(403, "FORBIDDEN", msg); }
    public static ApiException conflict(String code, String msg) { return new ApiException(409, code, msg); }
    public static ApiException bad(String msg) { return new ApiException(400, "BAD_REQUEST", msg); }
    public static ApiException invalid(String field, String msg) {
        return new ApiException(422, "VALIDATION_FAILED", "Validation failed", List.of(Map.of("field", field, "message", msg)));
    }
}
