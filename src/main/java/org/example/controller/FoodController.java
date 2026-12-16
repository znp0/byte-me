package org.example.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.example.dto.FoodDto;
import org.example.dto.FoodRequest;
import org.example.service.FoodService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Tag(name = "Food")
@ApiResponse(responseCode = "400", ref = "#/components/responses/BadRequest")
@ApiResponse(responseCode = "401", ref = "#/components/responses/Unauthorized")
@ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
@ApiResponse(responseCode = "503", ref = "#/components/responses/ServiceUnavailable")
@ApiResponse(responseCode = "500", ref = "#/components/responses/InternalServerError")
@RestController
@RequestMapping("/api/foods")
@RequiredArgsConstructor
public class FoodController {

    private final FoodService foodService;

    @Operation(operationId = "listActiveFoods", summary = "Xem danh sách món đang bán",
            description = """
                    Chỉ trả ACTIVE, kể cả món có tồn kho 0; sắp xếp id tăng dần, không phân trang. categoryId
                    không tồn tại trả 404 CATEGORY_NOT_FOUND; danh mục hợp lệ nhưng chưa có món ACTIVE trả 200 với
                    mảng rỗng.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @GetMapping
    public ResponseEntity<List<FoodDto>> getFoods(@RequestParam(required = false) Long categoryId) {
        return ResponseEntity.ok(foodService.getActiveFoods(categoryId));
    }

    @Operation(operationId = "getActiveFood", summary = "Xem chi tiết món đang bán",
            description = """
                    Món không tồn tại hoặc INACTIVE trả 404 FOOD_NOT_FOUND, áp dụng cả với ADMIN.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @GetMapping("/{id}")
    public ResponseEntity<FoodDto> getFoodById(@PathVariable Long id) {
        return ResponseEntity.ok(foodService.getFoodById(id));
    }

    @Operation(operationId = "searchActiveFoods", summary = "Tìm món đang bán theo từ khóa",
            description = """
                    Tìm chuỗi con trong tên hoặc mô tả, không phân biệt hoa thường; q được trim. Các ký tự %, _ và
                    ! được escape, không là wildcard do client chỉ định. Chỉ trả ACTIVE, kể cả tồn kho 0; id tăng
                    dần, không phân trang. Kiểm tra q trước categoryId; q sai trả 400 VALIDATION_ERROR, danh mục
                    không tồn tại trả 404 CATEGORY_NOT_FOUND, không có kết quả trả 200 với mảng rỗng.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @GetMapping("/search")
    public ResponseEntity<List<FoodDto>> searchFoods(
            @RequestParam String q,
            @RequestParam(required = false) Long categoryId) {
        return ResponseEntity.ok(foodService.searchFoods(q, categoryId));
    }

    @Operation(operationId = "createFood", summary = "Thêm món ăn",
            description = """
                    Chỉ ADMIN. categoryId phải tồn tại (404 CATEGORY_NOT_FOUND). Tên được trim và kiểm tra trùng
                    toàn thực đơn, kể cả món INACTIVE (409 FOOD_NAME_CONFLICT; race vi phạm UNIQUE trả CONFLICT).
                    stockQuantity null/bỏ qua mặc định 0; status null/bỏ qua mặc định ACTIVE. Có thể tạo trực tiếp
                    món INACTIVE.
                    """)
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "201", description = "Tạo thành công", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", ref = "#/components/responses/Forbidden")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @ApiResponse(responseCode = "415", ref = "#/components/responses/UnsupportedMediaType")
    @PostMapping
    public ResponseEntity<FoodDto> createFood(@Valid @RequestBody FoodRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(foodService.createFood(request));
    }

    @Operation(operationId = "updateFood", summary = "Cập nhật món ăn",
            description = """
                    Chỉ ADMIN; sửa được cả món INACTIVE. categoryId, name, price luôn bắt buộc. name được trim;
                    tên trùng món khác, kể cả INACTIVE, trả 409 FOOD_NAME_CONFLICT. description/imageUrl bỏ qua
                    hoặc null sẽ xóa giá trị cũ; stockQuantity/status bỏ qua hoặc null giữ nguyên. Có thể đặt
                    status ACTIVE để bán lại. Món không tồn tại trả 404 FOOD_NOT_FOUND; categoryId không tồn tại
                    trả 404 CATEGORY_NOT_FOUND.
                    """)
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", ref = "#/components/responses/Forbidden")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @ApiResponse(responseCode = "415", ref = "#/components/responses/UnsupportedMediaType")
    @PutMapping("/{id}")
    public ResponseEntity<FoodDto> updateFood(@PathVariable Long id, @Valid @RequestBody FoodRequest request) {
        return ResponseEntity.ok(foodService.updateFood(id, request));
    }

    @Operation(operationId = "deactivateFood", summary = "Ngừng bán món ăn",
            description = """
                    Chỉ ADMIN. Soft delete bằng trạng thái INACTIVE, giữ bản ghi và các tham chiếu. Gọi lại với
                    món đã INACTIVE vẫn trả 204, không có body. ID không tồn tại (kể cả ≤ 0) trả 404
                    FOOD_NOT_FOUND. Chỉ trả 400 VALIDATION_ERROR khi id không chuyển được sang int64 (không phải
                    số nguyên hoặc vượt miền int64).
                    """)
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "204", description = "Ngừng bán thành công", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @ApiResponse(responseCode = "403", ref = "#/components/responses/Forbidden")
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteFood(@PathVariable Long id) {
        foodService.deleteFood(id);
        return ResponseEntity.noContent().build();
    }
}
