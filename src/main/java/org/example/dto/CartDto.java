package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(name = "Cart",
        requiredProperties = {"id", "userId", "items"})
public record CartDto(
        @Schema(nullable = true) Long id,
        Long userId,
        List<CartItemDto> items) {}
