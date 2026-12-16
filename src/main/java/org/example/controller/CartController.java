package org.example.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.example.dto.AddToCartRequest;
import org.example.dto.CartDto;
import org.example.dto.UpdateCartItemRequest;
import org.example.service.CartService;
import org.example.common.CurrentUser;
import org.example.shared.api.AuthenticatedUser;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Tag(name = "Cart")
@SecurityRequirement(name = "bearerAuth")
@ApiResponse(responseCode = "401", ref = "#/components/responses/Unauthorized")
@ApiResponse(responseCode = "403", ref = "#/components/responses/Forbidden")
@ApiResponse(responseCode = "503", ref = "#/components/responses/ServiceUnavailable")
@ApiResponse(responseCode = "500", ref = "#/components/responses/InternalServerError")
@RestController
@RequestMapping("/api/cart")
@RequiredArgsConstructor
public class CartController {

    private final CartService cartService;

    @Operation(operationId = "getCurrentCart", summary = "Xem giỏ hàng hiện tại",
            description = """
                    Khách chưa có giỏ nhận 200 với `id: null` và `items: []`; thao tác đọc không tạo giỏ. Chỉ
                    CUSTOMER; giỏ được tạo ở lần thêm món đầu tiên. Các dòng theo id tăng dần. food là thông tin
                    hiện tại, không phải snapshot; món đã INACTIVE vẫn xuất hiện trong giỏ. Giỏ không giữ chỗ hoặc
                    trừ tồn kho.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @GetMapping
    public ResponseEntity<CartDto> getCart(@AuthenticationPrincipal AuthenticatedUser user) {
        long userId = CurrentUser.id(user);
        return ResponseEntity.ok(cartService.getCart(userId));
    }

    @Operation(operationId = "addCartItem", summary = "Thêm món vào giỏ",
            description = """
                    Chỉ CUSTOMER. Tạo giỏ nếu chưa có; món đã có thì cộng quantity vào dòng cũ. Món không tồn tại
                    trả 404 FOOD_NOT_FOUND; INACTIVE trả 409 FOOD_UNAVAILABLE. Không kiểm tra/trừ tồn kho. Tổng
                    quantity vượt 2147483647 trả 400 VALIDATION_ERROR. Thành công trả 200 với toàn bộ giỏ sau thao
                    tác.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", ref = "#/components/responses/BadRequest")
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @ApiResponse(responseCode = "415", ref = "#/components/responses/UnsupportedMediaType")
    @PostMapping("/items")
    public ResponseEntity<CartDto> addToCart(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody AddToCartRequest request) {
        long userId = CurrentUser.id(user);
        return ResponseEntity.ok(cartService.addToCart(userId, request));
    }

    @Operation(operationId = "updateCartItem", summary = "Đặt lại số lượng của một dòng giỏ hàng",
            description = """
                    Chỉ CUSTOMER; quantity thay thế số lượng hiện tại, không cộng dồn. Không kiểm tra trạng thái
                    món hoặc tồn kho. Chưa có giỏ, dòng không tồn tại hoặc thuộc giỏ người khác đều trả 404
                    CART_ITEM_NOT_FOUND. quantity = 0 trả 400 VALIDATION_ERROR; muốn xóa phải dùng DELETE. Trả 200
                    với toàn bộ giỏ.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", ref = "#/components/responses/BadRequest")
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @ApiResponse(responseCode = "415", ref = "#/components/responses/UnsupportedMediaType")
    @PutMapping("/items/{cartItemId}")
    public ResponseEntity<CartDto> updateCartItem(
            @AuthenticationPrincipal AuthenticatedUser user,
            @PathVariable Long cartItemId,
            @Valid @RequestBody UpdateCartItemRequest request) {
        long userId = CurrentUser.id(user);
        return ResponseEntity.ok(cartService.updateCartItem(userId, cartItemId, request));
    }

    @Operation(operationId = "removeCartItem", summary = "Xóa một dòng khỏi giỏ hàng",
            description = """
                    Chỉ CUSTOMER. Chưa có giỏ, dòng không tồn tại hoặc thuộc giỏ người khác đều trả 404
                    CART_ITEM_NOT_FOUND, kể cả gọi lại sau khi đã xóa. Trả 200 với toàn bộ giỏ còn lại; xóa dòng
                    cuối giữ nguyên bản ghi giỏ với items rỗng.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", ref = "#/components/responses/BadRequest")
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @DeleteMapping("/items/{cartItemId}")
    public ResponseEntity<CartDto> removeCartItem(
            @AuthenticationPrincipal AuthenticatedUser user,
            @PathVariable Long cartItemId) {
        long userId = CurrentUser.id(user);
        return ResponseEntity.ok(cartService.removeCartItem(userId, cartItemId));
    }
}
