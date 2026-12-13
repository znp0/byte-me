package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import org.example.entity.OrderStatus;
import org.example.entity.OrderType;
import org.example.entity.PaymentMethod;
import org.example.entity.Order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Schema(name = "Order",
        requiredProperties = {"id", "userId", "orderType", "status", "paymentMethod", "createdAt", "updatedAt", "items", "totalAmount"})
public record OrderDto(
        Long id,
        Long userId,
        OrderType orderType,
        OrderStatus status,
        @Schema(nullable = true) String tableNumber,
        @Schema(nullable = true) String recipientName,
        @Schema(nullable = true) String shippingPhone,
        @Schema(nullable = true) String shippingAddress,
        PaymentMethod paymentMethod,
        @Schema(nullable = true) String note,
        @Schema(nullable = true) Long confirmedBy,
        @Schema(nullable = true) Instant confirmedAt,
        @Schema(nullable = true) Instant cancelledAt,
        @Schema(nullable = true) Instant completedAt,
        Instant createdAt,
        Instant updatedAt,
        List<OrderItemDto> items,
        BigDecimal totalAmount) {

    public static OrderDto fromEntity(Order order) {
        List<OrderItemDto> items = order.getItems().stream().map(OrderItemDto::fromEntity).toList();
        // Sum item totals using snapshot prices.
        BigDecimal total = items.stream().map(OrderItemDto::lineTotal).reduce(new BigDecimal("0.00"), BigDecimal::add);
        return new OrderDto(order.getId(), order.getUserId(), order.getOrderType(), order.getStatus(),
                order.getTableNumber(), order.getRecipientName(), order.getShippingPhone(), order.getShippingAddress(),
                order.getPaymentMethod(), order.getNote(), order.getConfirmedBy(), order.getConfirmedAt(),
                order.getCancelledAt(), order.getCompletedAt(), order.getCreatedAt(), order.getUpdatedAt(),
                items, total);
    }
}
