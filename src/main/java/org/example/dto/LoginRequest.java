package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {"email", "password"},
        additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record LoginRequest(
        @Schema(example = "customer@example.com", minLength = 5) String email,
        @Schema(format = "password", minLength = 1, maxLength = 72, accessMode = Schema.AccessMode.WRITE_ONLY) String password) {
    @Override public String toString() { return "LoginRequest[REDACTED]"; }
}
