package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(requiredProperties = {"content", "page", "size", "totalElements"})
public record OrderPage(
        List<OrderDto> content,
        @Schema(minimum = "0") int page,
        @Schema(minimum = "1", maximum = "100") int size,
        @Schema(minimum = "0") long totalElements) {}
