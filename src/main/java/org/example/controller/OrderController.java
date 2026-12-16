package org.example.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.example.common.CurrentUser;
import org.example.dto.CreateOrderRequest;
import org.example.dto.OrderDto;
import org.example.dto.OrderPage;
import org.example.dto.StatusRequest;
import org.example.entity.OrderStatus;
import org.example.entity.OrderType;
import org.example.platform.checkout.CheckoutAdmissionGate;
import org.example.service.OrderService;
import org.example.shared.api.AuthenticatedUser;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.net.URI;

@Tag(name = "Order")
@SecurityRequirement(name = "bearerAuth")
@ApiResponse(responseCode = "400", ref = "#/components/responses/BadRequest")
@ApiResponse(responseCode = "401", ref = "#/components/responses/Unauthorized")
@ApiResponse(responseCode = "403", ref = "#/components/responses/Forbidden")
@ApiResponse(responseCode = "503", ref = "#/components/responses/ServiceUnavailable")
@ApiResponse(responseCode = "500", ref = "#/components/responses/InternalServerError")
@RestController
@RequestMapping(path = "/api/orders", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;
    private final ObjectProvider<CheckoutAdmissionGate> checkoutAdmission;

    @Operation(operationId = "createOrder", summary = "Tạo đơn từ giỏ hàng hiện tại",
            description = """
                    CUSTOMER đặt các món trong giỏ. Cổng giới hạn đồng thời hữu hạn (admission control) kiểm soát
                    tải Checkout trước khi mở transaction DB; nếu hàng đợi đầy hoặc quá hạn chờ trả 503
                    CHECKOUT_OVERLOADED kèm Retry-After. Hết kết nối hoặc quá hạn JDBC/transaction trả 503
                    DB_CONNECTION_TIMEOUT hoặc DB_TIMEOUT kèm Retry-After. Server khóa chủ giỏ, giữ tồn kho theo ID
                    món tăng dần, lưu đơn PENDING và xóa các dòng giỏ trong cùng giao dịch. Giá và tên món lấy từ
                    server. DINE_IN cần tableNumber và thanh toán CASH hoặc BANK_TRANSFER. DELIVERY cần recipientName,
                    shippingPhone, shippingAddress và thanh toán COD hoặc BANK_TRANSFER.
                    Giỏ rỗng trả 400 EMPTY_CART. Món ngừng bán, thiếu kho hoặc xung đột khóa trả 409
                    FOOD_UNAVAILABLE, INSUFFICIENT_STOCK hoặc CONCURRENT_UPDATE.
                    """)
    @ApiResponse(responseCode = "201", description = "Tạo thành công", useReturnTypeSchema = true,
            headers = {
                    @Header(name = "Location", schema = @Schema(type = "string", example = "/api/orders/1001")),
                    @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store"))
            })
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @ApiResponse(responseCode = "415", ref = "#/components/responses/UnsupportedMediaType")
    @PostMapping
    public ResponseEntity<OrderDto> create(@AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody CreateOrderRequest request) {
        // Enforce checkout admission concurrency limits before entering @Transactional.
        long customerId = CurrentUser.id(user);
        CheckoutAdmissionGate gate = checkoutAdmission.getIfAvailable(CheckoutAdmissionGate::disabled);
        OrderDto order = gate.execute(() -> orderService.create(customerId, request));
        // Return the new order's location.
        return ResponseEntity.created(URI.create("/api/orders/" + order.id()))
                .cacheControl(CacheControl.noStore()).body(order);
    }

    @Operation(operationId = "listOrders", summary = "Liệt kê đơn theo quyền của người dùng hiện tại",
            description = """
                    Chỉ CUSTOMER/EMPLOYEE; ADMIN trả 403 FORBIDDEN. CUSTOMER luôn chỉ thấy đơn của mình, mặc định
                    mọi trạng thái. EMPLOYEE mặc định xem đơn của mọi khách ở
                    PENDING/CONFIRMED/PROCESSING/SHIPPING; nếu truyền status thì lọc đúng trạng thái đó, kể cả
                    COMPLETED/CANCELLED. orderType kết hợp với status bằng AND. Sắp xếp createdAt giảm dần, rồi id
                    giảm dần. Không có kết quả hoặc page vượt số trang trả 200 với content rỗng; totalElements là
                    số đơn khớp bộ lọc, không phải số dòng của trang hiện tại. page * size phải ≤ 2147483647; phân
                    trang sai hoặc tên enum sai trả 400 VALIDATION_ERROR.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store")))
    @GetMapping
    public ResponseEntity<OrderPage> list(@AuthenticationPrincipal AuthenticatedUser user,
            @RequestParam(required = false) OrderStatus status, @RequestParam(required = false) OrderType orderType,
            @RequestParam(defaultValue = "0") @Schema(minimum = "0") int page, @RequestParam(defaultValue = "20") @Schema(minimum = "1", maximum = "100") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(orderService.list(CurrentUser.id(user), user.role(), status, orderType, page, size));
    }

    @Operation(operationId = "getOrder", summary = "Xem đơn hàng và snapshot món",
            description = """
                    Chỉ CUSTOMER/EMPLOYEE. EMPLOYEE xem được mọi đơn, kể cả COMPLETED/CANCELLED, không bị giới hạn
                    bởi queue mặc định của GET /api/orders. CUSTOMER xem đơn của mình; đơn tồn tại nhưng thuộc
                    người khác trả 403 FORBIDDEN. ADMIN/sai role hoặc sub không parse được thành int64 > 0 cũng
                    trả 403. Đơn không tồn tại trả 404 ORDER_NOT_FOUND; JWT thiếu/sai/hết hạn trả 401.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store")))
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @GetMapping("/{orderId}")
    public ResponseEntity<OrderDto> get(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable long orderId) {
        return ok(orderService.get(CurrentUser.id(user), user.role(), orderId));
    }

    @Operation(operationId = "cancelOrder", summary = "CUSTOMER hủy đơn PENDING của mình",
            description = """
                    Chỉ CUSTOMER. Đơn không tồn tại trả 404 ORDER_NOT_FOUND; đơn của người khác trả 403 FORBIDDEN.
                    Khóa dòng đơn và khóa món theo ID tăng dần (FOR UPDATE) để các thao tác đồng thời xếp hàng xử
                    lý tuần tự; chỉ PENDING được chuyển sang CANCELLED, các trạng thái khác (kể cả đã CANCELLED)
                    trả 409 INVALID_ORDER_TRANSITION. Hoàn kho từng dòng (kể cả món INACTIVE), ghi
                    cancelledAt/updatedAt trong cùng transaction; giữ bản ghi đơn và snapshot món. Trả 200 với đơn
                    sau hủy; xung đột khóa trả 409 CONCURRENT_UPDATE, tràn giới hạn tồn kho trả 409
                    STOCK_OVERFLOW.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store")))
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @DeleteMapping("/{orderId}")
    public ResponseEntity<OrderDto> cancel(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable long orderId) {
        return ok(orderService.cancel(CurrentUser.id(user), orderId));
    }

    @Operation(operationId = "confirmOrder", summary = "EMPLOYEE xác nhận đơn PENDING",
            description = """
                    Chỉ EMPLOYEE; không cần body. Khóa dòng đơn (FOR UPDATE) trước khi kiểm tra trạng thái để xử
                    lý tuần tự khi có hủy/xác nhận đồng thời (yêu cầu đến sau trả 409 INVALID_ORDER_TRANSITION,
                    xung đột khóa trả 409 CONCURRENT_UPDATE). Tương đương PUT status=CONFIRMED: chỉ PENDING được
                    xác nhận; ghi confirmedBy bằng ID nhân viên từ JWT và confirmedAt, updatedAt. Đơn không tồn
                    tại trả 404 ORDER_NOT_FOUND; mọi trạng thái khác, kể cả CONFIRMED, trả 409
                    INVALID_ORDER_TRANSITION.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store")))
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @PostMapping("/{orderId}/confirm")
    public ResponseEntity<OrderDto> confirm(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable long orderId) {
        return ok(orderService.confirm(CurrentUser.id(user), orderId));
    }

    @Operation(operationId = "updateOrderStatus", summary = "EMPLOYEE chuyển trạng thái hoặc hủy đơn",
            description = """
                    Chỉ EMPLOYEE; áp dụng cho đơn của mọi khách. Các bước chuyển duy nhất:
                    - PENDING → CONFIRMED hoặc CANCELLED.
                    - CONFIRMED → PROCESSING hoặc CANCELLED.
                    - PROCESSING → COMPLETED (DINE_IN), SHIPPING (DELIVERY), hoặc CANCELLED.
                    - SHIPPING → COMPLETED; COMPLETED/CANCELLED không chuyển tiếp.

                    status=PENDING luôn trả 400 VALIDATION_ERROR, trước khi tìm đơn.
                    Bước chuyển khác không hợp lệ, kể cả gửi lại trạng thái hiện tại, trả
                    409 INVALID_ORDER_TRANSITION; đơn không tồn tại trả 404 ORDER_NOT_FOUND.
                    Chuyển CONFIRMED ghi confirmedBy/confirmedAt như route confirm; mọi lần
                    chuyển cập nhật updatedAt, COMPLETED ghi completedAt, CANCELLED ghi
                    cancelledAt và hoàn kho trong cùng transaction. Không hủy được SHIPPING.
                    Khóa dòng đơn và khóa món theo ID tăng dần (FOR UPDATE) để các yêu cầu
                    chuyển trạng thái/hủy đồng thời chạy tuần tự, đảm bảo chỉ hoàn kho tối đa
                    một lần; xung đột khóa trả 409 CONCURRENT_UPDATE, tràn giới hạn tồn kho
                    trả 409 STOCK_OVERFLOW.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store")))
    @ApiResponse(responseCode = "404", ref = "#/components/responses/NotFound")
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @ApiResponse(responseCode = "415", ref = "#/components/responses/UnsupportedMediaType")
    @PutMapping("/{orderId}/status")
    public ResponseEntity<OrderDto> updateStatus(@AuthenticationPrincipal AuthenticatedUser user,
            @PathVariable long orderId, @Valid @RequestBody StatusRequest request) {
        return ok(orderService.updateStatus(CurrentUser.id(user), orderId, request.status()));
    }

    private static ResponseEntity<OrderDto> ok(OrderDto order) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(order);
    }
}
