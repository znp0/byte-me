package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.example.entity.OrderType;
import org.example.entity.PaymentMethod;

// Items come from the customer's cart.
public record CreateOrderRequest(
        @NotNull(message = "orderType là bắt buộc")
        OrderType orderType,

        @Schema(nullable = true)
        @Size(max = 20, message = "tableNumber tối đa 20 ký tự")
        String tableNumber,

        @Schema(nullable = true)
        @Size(max = 150, message = "recipientName tối đa 150 ký tự")
        String recipientName,

        @Schema(nullable = true)
        @Size(max = 20, message = "shippingPhone tối đa 20 ký tự")
        String shippingPhone,

        @Schema(nullable = true)
        @Size(max = 500, message = "shippingAddress tối đa 500 ký tự")
        String shippingAddress,

        @NotNull(message = "paymentMethod là bắt buộc")
        PaymentMethod paymentMethod,

        @Schema(nullable = true)
        @Size(max = 500, message = "note tối đa 500 ký tự")
        String note) {
}
