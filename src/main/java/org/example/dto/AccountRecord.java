package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Objects;
import org.example.entity.AccountStatus;
import org.example.shared.api.Role;

@Schema(name = "Account",
        requiredProperties = {"id", "fullName", "email", "phone", "role", "status"})
public record AccountRecord(
        String id,
        @Schema(maxLength = 150) String fullName,
        @Schema(format = "email")
        String email,
        String phone,
        Role role,
        AccountStatus status) {
    public AccountRecord {
        if (id == null || id.isBlank() || fullName == null || fullName.isBlank()
                || email == null || email.isBlank() || phone == null || phone.isBlank())
            throw new IllegalArgumentException("Account thiếu dữ liệu bắt buộc");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(status, "status");
    }
}
