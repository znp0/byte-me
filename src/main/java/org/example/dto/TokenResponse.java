package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {"accessToken", "tokenType", "expiresIn", "user"})
public record TokenResponse(
        String accessToken,
        @Schema(allowableValues = "Bearer")
        String tokenType,
        @Schema(example = "5400", minimum = "1") long expiresIn,
        AccountRecord user) {
    @Override public String toString() { return "TokenResponse[REDACTED]"; }
}
