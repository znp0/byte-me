package org.example;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.example.service.CartService;
import org.example.common.BusinessException;
import org.example.dto.FoodDto;
import org.example.service.FoodService;
import org.example.dto.*;
import org.example.entity.*;
import org.example.repository.OrderRepository;
import org.example.service.OrderService;
import org.example.shared.api.Role;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderServiceTest {
    static final Instant NOW = Instant.parse("2026-10-08T02:00:00Z");
    static final long CUSTOMER = 4;
    static final long EMPLOYEE = 2;
    OrderRepository orders;
    CartService carts;
    FoodService foods;
    OrderService service;

    @BeforeEach void setUp() {
        orders = mock(OrderRepository.class);
        carts = mock(CartService.class);
        foods = mock(FoodService.class);
        service = new OrderService(orders, carts, foods, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    static CreateOrderRequest dineIn() {
        return new CreateOrderRequest(OrderType.DINE_IN, " B05 ", null, null, null, PaymentMethod.CASH, " Ít cay ");
    }

    static Order order(OrderType type, OrderStatus status) {
        boolean confirmed = status != OrderStatus.PENDING;
        Order order = Order.builder().id(1001L).userId(4L).orderType(type).status(status)
                .tableNumber(type == OrderType.DINE_IN ? "B05" : null)
                .recipientName(type == OrderType.DELIVERY ? "Khách" : null)
                .shippingPhone(type == OrderType.DELIVERY ? "0900000004" : null)
                .shippingAddress(type == OrderType.DELIVERY ? "Địa chỉ" : null)
                .paymentMethod(PaymentMethod.BANK_TRANSFER)
                .confirmedBy(confirmed ? 2L : null).confirmedAt(confirmed ? NOW.minusSeconds(60) : null)
                .cancelledAt(status == OrderStatus.CANCELLED ? NOW.minusSeconds(30) : null)
                .completedAt(status == OrderStatus.COMPLETED ? NOW.minusSeconds(30) : null)
                .createdAt(NOW.minusSeconds(120)).updatedAt(NOW.minusSeconds(30)).build();
        order.getItems().add(OrderItem.builder().order(order).foodId(1L).foodName("Tên snapshot")
                .unitPrice(new BigDecimal("65000.00")).quantity(2).build());
        return order;
    }

    static FoodDto food(long id, String name, String price) {
        return new FoodDto(id, 1L, name, null, new BigDecimal(price), null, 10, "ACTIVE");
    }

    static void assertCode(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(BusinessException.class, action).code());
    }

    @Test void checkoutUsesServerPricesInCartOrderAndClearsCartLast() {
        var cart = new LinkedHashMap<Long, Integer>();
        cart.put(5L, 1);
        cart.put(1L, 2);
        when(carts.getItemsForCheckout(4)).thenReturn(cart);
        when(foods.reserveStock(1, 2)).thenReturn(food(1, "Phở", "65000.00"));
        when(foods.reserveStock(5, 1)).thenReturn(food(5, "Trà", "25000.00"));
        when(orders.save(any())).thenAnswer(call -> {
            Order input = call.getArgument(0);
            input.setId(1010L);
            return input;
        });

        var result = service.create(CUSTOMER, dineIn());

        assertEquals(1010L, result.id());
        assertEquals(4L, result.userId());
        assertEquals(OrderStatus.PENDING, result.status());
        assertEquals("B05", result.tableNumber());
        assertEquals("Ít cay", result.note());
        assertEquals(NOW, result.createdAt());
        assertEquals(List.of(5L, 1L), result.items().stream().map(OrderItemDto::foodId).toList());
        assertEquals("Phở", result.items().get(1).foodName());
        assertEquals(new BigDecimal("130000.00"), result.items().get(1).lineTotal());
        assertEquals(new BigDecimal("155000.00"), result.totalAmount());
        var sequence = inOrder(carts, foods, orders);
        sequence.verify(carts).getItemsForCheckout(4);
        sequence.verify(foods).reserveStock(1, 2);
        sequence.verify(foods).reserveStock(5, 1);
        sequence.verify(orders).save(any());
        sequence.verify(carts).clearCart(4);
    }

    @Test void missingCartIsEmptyCartAndDoesNotTouchFoodsOrOrders() {
        when(carts.getItemsForCheckout(4)).thenReturn(Map.of());
        assertCode("EMPTY_CART", () -> service.create(CUSTOMER, dineIn()));
        verifyNoInteractions(orders, foods);
        verify(carts, never()).clearCart(anyLong());
    }

    @Test void appliesOrderTypeRulesBeforeCallingCart() {
        for (var input : List.of(
                new CreateOrderRequest(OrderType.DINE_IN, null, null, null, null, PaymentMethod.CASH, null),
                new CreateOrderRequest(OrderType.DINE_IN, " ", null, null, null, PaymentMethod.CASH, null),
                new CreateOrderRequest(OrderType.DINE_IN, "B05", "Khách", null, null, PaymentMethod.CASH, null),
                new CreateOrderRequest(OrderType.DINE_IN, "B05", null, null, null, PaymentMethod.COD, null),
                new CreateOrderRequest(OrderType.DELIVERY, null, "Khách", "0900000004", "Địa chỉ", PaymentMethod.CASH, null),
                new CreateOrderRequest(OrderType.DELIVERY, "B05", "Khách", "0900000004", "Địa chỉ", PaymentMethod.COD, null),
                new CreateOrderRequest(OrderType.DELIVERY, null, null, "0900000004", "Địa chỉ", PaymentMethod.COD, null),
                new CreateOrderRequest(OrderType.DELIVERY, null, "Khách", "0900000004", " ", PaymentMethod.COD, null))) {
            assertCode("VALIDATION_ERROR", () -> service.create(CUSTOMER, input));
        }
        verifyNoInteractions(carts, orders, foods);
    }

    @Test void deliveryKeepsTrimmedRecipientAndBlankNoteBecomesNull() {
        when(carts.getItemsForCheckout(4)).thenReturn(Map.of(1L, 1));
        when(foods.reserveStock(1, 1)).thenReturn(food(1, "Phở", "65000.00"));
        when(orders.save(any())).thenAnswer(call -> call.getArgument(0));
        var result = service.create(CUSTOMER, new CreateOrderRequest(OrderType.DELIVERY, null, " Khách ",
                " 0900000004 ", " Địa chỉ ", PaymentMethod.BANK_TRANSFER, "  "));
        assertEquals("Khách", result.recipientName());
        assertEquals("0900000004", result.shippingPhone());
        assertEquals("Địa chỉ", result.shippingAddress());
        assertNull(result.tableNumber());
        assertNull(result.note());
    }

    @Test void emptyCartOrFoodFailureNeverSavesOrClears() {
        when(carts.getItemsForCheckout(4)).thenReturn(new LinkedHashMap<>());
        assertCode("EMPTY_CART", () -> service.create(CUSTOMER, dineIn()));
        when(carts.getItemsForCheckout(4)).thenReturn(Map.of(1L, 2));
        for (String code : List.of("INSUFFICIENT_STOCK", "FOOD_UNAVAILABLE")) {
            doThrow(BusinessException.conflict(code, code)).when(foods).reserveStock(1, 2);
            assertCode(code, () -> service.create(CUSTOMER, dineIn()));
        }
        doThrow(BusinessException.notFound("FOOD_NOT_FOUND", "missing")).when(foods).reserveStock(1, 2);
        assertCode("FOOD_NOT_FOUND", () -> service.create(CUSTOMER, dineIn()));
        verifyNoInteractions(orders);
        verify(carts, never()).clearCart(anyLong());
    }

    @Test void customerListIsAlwaysScopedAndEmployeeDefaultsToActiveOrders() {
        when(orders.findPage(any(), any(), any(), anyInt(), anyInt())).thenReturn(List.of(order(OrderType.DINE_IN, OrderStatus.PENDING)));
        when(orders.countMatching(any(), any(), any())).thenReturn(7L);
        var page = service.list(CUSTOMER, Role.CUSTOMER, null, null, 0, 20);
        assertEquals(7L, page.totalElements());
        assertEquals(1, page.content().size());
        assertEquals(new BigDecimal("130000.00"), page.content().getFirst().totalAmount());
        verify(orders).findPage(4L, List.of(OrderStatus.values()), null, 0, 20);
        verify(orders).countMatching(4L, List.of(OrderStatus.values()), null);

        var active = List.of(OrderStatus.PENDING, OrderStatus.CONFIRMED, OrderStatus.PROCESSING, OrderStatus.SHIPPING);
        service.list(EMPLOYEE, Role.EMPLOYEE, null, null, 0, 20);
        verify(orders).findPage(null, active, null, 0, 20);
        service.list(EMPLOYEE, Role.EMPLOYEE, OrderStatus.PENDING, OrderType.DINE_IN, 1, 5);
        verify(orders).findPage(null, List.of(OrderStatus.PENDING), OrderType.DINE_IN, 1, 5);
        service.list(CUSTOMER, Role.CUSTOMER, OrderStatus.COMPLETED, OrderType.DELIVERY, 2, 100);
        verify(orders).findPage(4L, List.of(OrderStatus.COMPLETED), OrderType.DELIVERY, 2, 100);

        assertCode("VALIDATION_ERROR", () -> service.list(CUSTOMER, Role.CUSTOMER, null, null, -1, 20));
        assertCode("VALIDATION_ERROR", () -> service.list(CUSTOMER, Role.CUSTOMER, null, null, 0, 0));
        assertCode("VALIDATION_ERROR", () -> service.list(CUSTOMER, Role.CUSTOMER, null, null, 0, 101));
        assertCode("VALIDATION_ERROR", () -> service.list(CUSTOMER, Role.CUSTOMER, null, null, Integer.MAX_VALUE, 20));
        service.list(CUSTOMER, Role.CUSTOMER, null, null, Integer.MAX_VALUE / 100, 100);
    }

    @Test void ownershipIsCheckedBeforeAnyMutation() {
        when(orders.findById(1001L)).thenReturn(Optional.of(order(OrderType.DELIVERY, OrderStatus.PENDING)));
        when(orders.lockById(1001L)).thenReturn(Optional.of(order(OrderType.DELIVERY, OrderStatus.PENDING)));
        assertCode("FORBIDDEN", () -> service.get(5, Role.CUSTOMER, 1001));
        assertCode("FORBIDDEN", () -> service.cancel(5, 1001));
        assertEquals(1001L, service.get(CUSTOMER, Role.CUSTOMER, 1001).id());
        assertEquals(1001L, service.get(EMPLOYEE, Role.EMPLOYEE, 1001).id());
        assertCode("ORDER_NOT_FOUND", () -> service.get(CUSTOMER, Role.CUSTOMER, 9999));
        assertCode("ORDER_NOT_FOUND", () -> service.cancel(CUSTOMER, 9999));
        assertCode("ORDER_NOT_FOUND", () -> service.updateStatus(EMPLOYEE, 9999, OrderStatus.CONFIRMED));
        for (long missing : new long[]{0, -1}) {
            assertCode("ORDER_NOT_FOUND", () -> service.get(CUSTOMER, Role.CUSTOMER, missing));
            assertCode("ORDER_NOT_FOUND", () -> service.cancel(CUSTOMER, missing));
            assertCode("ORDER_NOT_FOUND", () -> service.confirm(EMPLOYEE, missing));
        }
        clearInvocations(orders);
        assertCode("VALIDATION_ERROR", () -> service.updateStatus(EMPLOYEE, 1001, OrderStatus.PENDING));
        verify(orders, never()).lockById(any());
        verify(orders, never()).save(any());
        verifyNoInteractions(foods, carts);
    }

    @Test void everyStatusTransitionMatchesServingTypeAndConfirmationMetadata() {
        for (var type : OrderType.values()) {
            for (var current : OrderStatus.values()) {
                for (var next : OrderStatus.values()) {
                    if (next == OrderStatus.PENDING) continue;
                    var existing = order(type, current);
                    Long confirmedBefore = existing.getConfirmedBy();
                    when(orders.lockById(1001L)).thenReturn(Optional.of(existing));
                    boolean allowed = (current == OrderStatus.PENDING && (next == OrderStatus.CONFIRMED || next == OrderStatus.CANCELLED))
                            || (current == OrderStatus.CONFIRMED && (next == OrderStatus.PROCESSING || next == OrderStatus.CANCELLED))
                            || (current == OrderStatus.PROCESSING && (next == OrderStatus.CANCELLED
                                || next == (type == OrderType.DINE_IN ? OrderStatus.COMPLETED : OrderStatus.SHIPPING)))
                            || (current == OrderStatus.SHIPPING && next == OrderStatus.COMPLETED);
                    if (allowed) {
                        var result = service.updateStatus(EMPLOYEE, 1001, next);
                        assertEquals(next, result.status());
                        assertEquals(NOW, result.updatedAt());
                        if (next == OrderStatus.CONFIRMED) {
                            assertEquals(2L, result.confirmedBy());
                            assertEquals(NOW, result.confirmedAt());
                        } else assertEquals(confirmedBefore, result.confirmedBy());
                        if (next == OrderStatus.CANCELLED) assertEquals(NOW, result.cancelledAt());
                        if (next == OrderStatus.COMPLETED) assertEquals(NOW, result.completedAt());
                    } else {
                        assertCode("INVALID_ORDER_TRANSITION", () -> service.updateStatus(EMPLOYEE, 1001, next));
                        assertEquals(current, existing.getStatus());
                    }
                }
            }
        }
        verify(foods, times(6)).releaseStock(1, 2);
        verify(orders, never()).findById(any());
    }

    @Test void confirmIsPendingToConfirmedOnly() {
        when(orders.lockById(1001L)).thenReturn(Optional.of(order(OrderType.DINE_IN, OrderStatus.PENDING)));
        var confirmed = service.confirm(EMPLOYEE, 1001);
        assertEquals(OrderStatus.CONFIRMED, confirmed.status());
        assertEquals(2L, confirmed.confirmedBy());
        when(orders.lockById(1001L)).thenReturn(Optional.of(order(OrderType.DINE_IN, OrderStatus.CONFIRMED)));
        assertCode("INVALID_ORDER_TRANSITION", () -> service.confirm(EMPLOYEE, 1001));
        verify(orders, never()).findById(any());
    }

    @Test void customerCanOnlyCancelPendingAndStockIsRestoredOnce() {
        var pending = order(OrderType.DELIVERY, OrderStatus.PENDING);
        pending.getItems().add(OrderItem.builder().order(pending).foodId(3L).foodName("Trà")
                .unitPrice(new BigDecimal("25000.00")).quantity(1).build());
        pending.getItems().addFirst(OrderItem.builder().order(pending).foodId(7L).foodName("Chè")
                .unitPrice(new BigDecimal("30000.00")).quantity(4).build());
        when(orders.lockById(1001L)).thenReturn(Optional.of(pending));
        var cancelled = service.cancel(CUSTOMER, 1001);
        assertEquals(OrderStatus.CANCELLED, cancelled.status());
        assertNull(cancelled.confirmedBy());
        assertEquals(NOW, cancelled.cancelledAt());
        assertEquals(List.of(7L, 1L, 3L), cancelled.items().stream().map(OrderItemDto::foodId).toList());
        var sequence = inOrder(foods);
        sequence.verify(foods).releaseStock(1, 2);
        sequence.verify(foods).releaseStock(3, 1);
        sequence.verify(foods).releaseStock(7, 4);

        assertCode("INVALID_ORDER_TRANSITION", () -> service.cancel(CUSTOMER, 1001));
        for (var status : List.of(OrderStatus.CONFIRMED, OrderStatus.PROCESSING, OrderStatus.SHIPPING, OrderStatus.COMPLETED)) {
            when(orders.lockById(1001L)).thenReturn(Optional.of(order(OrderType.DELIVERY, status)));
            assertCode("INVALID_ORDER_TRANSITION", () -> service.cancel(CUSTOMER, 1001));
        }
        verify(foods, times(1)).releaseStock(1, 2);
        verify(orders, never()).findById(any());
    }

    @Test void employeeCancellationRestoresStockInAscendingFoodIdOrder() {
        var confirmed = order(OrderType.DELIVERY, OrderStatus.CONFIRMED);
        confirmed.getItems().add(OrderItem.builder().order(confirmed).foodId(3L).foodName("Trà")
                .unitPrice(new BigDecimal("25000.00")).quantity(1).build());
        confirmed.getItems().addFirst(OrderItem.builder().order(confirmed).foodId(7L).foodName("Chè")
                .unitPrice(new BigDecimal("30000.00")).quantity(4).build());
        when(orders.lockById(1001L)).thenReturn(Optional.of(confirmed));

        var cancelled = service.updateStatus(EMPLOYEE, 1001, OrderStatus.CANCELLED);

        assertEquals(OrderStatus.CANCELLED, cancelled.status());
        assertEquals(List.of(7L, 1L, 3L), cancelled.items().stream().map(OrderItemDto::foodId).toList());
        var sequence = inOrder(foods);
        sequence.verify(foods).releaseStock(1, 2);
        sequence.verify(foods).releaseStock(3, 1);
        sequence.verify(foods).releaseStock(7, 4);
        verify(orders, never()).findById(any());
    }
}
