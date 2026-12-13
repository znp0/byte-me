package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import org.example.entity.OrderItem;

import java.math.BigDecimal;

@Schema(name = "OrderItem",
        requiredProperties = {"foodId", "foodName", "unitPrice", "quantity", "lineTotal"})
public record OrderItemDto(
        Long foodId,
        String foodName,
        BigDecimal unitPrice,
        @Schema(minimum = "1", maximum = "2147483647") int quantity,
        BigDecimal lineTotal) {
    public static OrderItemDto fromEntity(OrderItem item) {
        // Line total = price times quantity.
        return new OrderItemDto(item.getFoodId(), item.getFoodName(), item.getUnitPrice(), item.getQuantity(),
                item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity())));
    }
}
