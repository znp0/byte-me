package org.example.repository;

import java.math.BigDecimal;
import org.example.dto.CartItemDto;
import org.example.dto.FoodDto;

// Scalar projection: reading a cart does not populate the persistence context.
public record CartReadRow(
        Long cartId, Long userId, Long itemId, Integer quantity,
        Long foodId, Long categoryId, String name, String description,
        BigDecimal price, String imageUrl, Integer stockQuantity, String status) {

    CartItemDto toItemDto() {
        return new CartItemDto(itemId,
                new FoodDto(foodId, categoryId, name, description, price, imageUrl, stockQuantity, status),
                quantity);
    }
}
