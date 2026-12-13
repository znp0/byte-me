package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import org.example.entity.Food;

import java.math.BigDecimal;

@Schema(name = "Food",
        requiredProperties = {"id", "categoryId", "name", "price", "stockQuantity", "status"})
public record FoodDto(
        Long id,
        Long categoryId,
        String name,
        @Schema(nullable = true) String description,
        BigDecimal price,
        @Schema(nullable = true) String imageUrl,
        Integer stockQuantity,
        @Schema(allowableValues = {"ACTIVE", "INACTIVE"}) String status) {

    public static FoodDto fromEntity(Food food) {
        return new FoodDto(food.getId(), food.getCategoryId(), food.getName(), food.getDescription(),
                food.getPrice(), food.getImageUrl(), food.getStockQuantity(), food.getStatus());
    }
}
