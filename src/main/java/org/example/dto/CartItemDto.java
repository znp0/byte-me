package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;


@Schema(name = "CartItem",
        requiredProperties = {"id", "food", "quantity"})
public record CartItemDto(
        Long id,
        FoodDto food,
        @Schema(minimum = "1", maximum = "2147483647") Integer quantity) {}
