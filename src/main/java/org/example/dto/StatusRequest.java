package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import org.example.entity.OrderStatus;

@Schema(name = "UpdateOrderStatusRequest")
public record StatusRequest(
        @NotNull(message = "status là bắt buộc")
        OrderStatus status) {
}
