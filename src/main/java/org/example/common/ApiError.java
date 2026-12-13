package org.example.common;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(requiredProperties = {"status", "code", "message", "path", "fieldErrors"})
public record ApiError(
        @Schema(minimum = "400", maximum = "599") int status,
        String code,
        String message,
        String path,
        List<FieldError> fieldErrors) {
    @Schema(requiredProperties = {"field", "message"})
    public record FieldError(String field, String message) {}

    public ApiError(int status, String code, String message, String path) {
        this(status, code, message, path, List.of());
    }
}
