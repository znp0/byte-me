package org.example.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record AddToCartRequest(
        @NotNull(message = "foodId là bắt buộc")
        @Positive(message = "foodId phải là số dương")
        @Schema(minimum = "1")
        Long foodId,

        @NotNull(message = "Số lượng là bắt buộc")
        @Min(value = 1, message = "Số lượng tối thiểu là 1")
        @Schema(maximum = "2147483647")
        Integer quantity) {
}
