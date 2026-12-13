package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {"fullName", "email", "phone", "password", "confirmPassword"},
        additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record RegisterRequest(
        @Schema(minLength = 1) String fullName,
        @Schema(example = "customer@example.com", minLength = 5) String email,
        @Schema(example = "0900000001", pattern = "^[\\x00-\\x20]*(?:0[0-9]{9}|\\+[1-9][0-9]{7,14})[\\x00-\\x20]*$") String phone,
        @Schema(format = "password", minLength = 8, maxLength = 72, accessMode = Schema.AccessMode.WRITE_ONLY) String password,
        @Schema(format = "password", minLength = 8, maxLength = 72, accessMode = Schema.AccessMode.WRITE_ONLY) String confirmPassword) {
    @Override public String toString() { return "RegisterRequest[REDACTED]"; }
}
