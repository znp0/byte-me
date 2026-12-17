package org.example;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.LinkedHashMap;
import org.example.common.BusinessException;
import org.example.dto.FoodDto;
import org.example.dto.FoodRequest;
import org.example.entity.Food;
import org.example.repository.CategoryRepository;
import org.example.repository.FoodRepository;
import org.example.service.FoodService;
import org.junit.jupiter.api.Test;

class FoodServiceTest {
    private final FoodRepository foods = mock(FoodRepository.class);
    private final CategoryRepository categories = mock(CategoryRepository.class);
    private final FoodService service = new FoodService(foods, categories);

    @Test void emptyReservationDoesNotQueryTheDatabase() {
        assertTrue(service.reserveStock(Map.of()).isEmpty());
        verifyNoInteractions(foods, categories);
    }

    @Test void batchReservationLocksSortedIdsAndKeepsServerSnapshots() {
        var first = food(1, 10, "ACTIVE");
        var second = food(5, 20, "ACTIVE");
        var request = new LinkedHashMap<Long, Integer>();
        request.put(5L, 3);
        request.put(1L, 2);
        when(foods.findAllForUpdate(List.of(1L, 5L))).thenReturn(List.of(first, second));
        var snapshots = service.reserveStock(request);
        assertEquals(List.of(1L, 5L), snapshots.keySet().stream().toList());
        assertEquals(8, snapshots.get(1L).stockQuantity());
        assertEquals(17, snapshots.get(5L).stockQuantity());
        assertEquals(first.getPrice(), snapshots.get(1L).price());
        assertEquals(List.of(5L, 1L), request.keySet().stream().toList());
        verify(foods, never()).findForUpdate(anyLong());
    }

    @Test void batchReservationPreservesMissingUnavailableAndInsufficientErrors() {
        when(foods.findAllForUpdate(List.of(1L))).thenReturn(List.of());
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.reserveStock(Map.of(1L, 1)));
        when(foods.findAllForUpdate(List.of(1L))).thenReturn(List.of(food(1, 10, "INACTIVE")));
        assertError(BusinessException.Type.CONFLICT, "FOOD_UNAVAILABLE", () -> service.reserveStock(Map.of(1L, 1)));
        when(foods.findAllForUpdate(List.of(1L))).thenReturn(List.of(food(1, 0, "ACTIVE")));
        assertError(BusinessException.Type.CONFLICT, "INSUFFICIENT_STOCK", () -> service.reserveStock(Map.of(1L, 1)));
    }

    private static FoodRequest request(String name) {
        return request(1L, name);
    }

    private static FoodRequest request(long categoryId, String name) {
        return new FoodRequest(categoryId, name, null, new BigDecimal("50000"), null, null, null);
    }

    private static Food food(long id, int stock, String status) {
        return Food.builder().id(id).categoryId(1L).name("Phở").price(new BigDecimal("40000.00"))
                .stockQuantity(stock).status(status).build();
    }

    private static void assertError(BusinessException.Type type, String code, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(BusinessException.class, action);
        assertEquals(type, error.type());
        assertEquals(code, error.code());
    }

    @Test void updateWithoutStockOrStatusKeepsCurrentValues() {
        var food = food(7, 25, "INACTIVE");
        when(foods.findForUpdate(7L)).thenReturn(Optional.of(food));
        when(categories.existsById(1L)).thenReturn(true);

        var result = service.updateFood(7L, request("Phở bò"));

        assertEquals(25, result.stockQuantity());
        assertEquals("INACTIVE", result.status());
        assertEquals(new BigDecimal("50000"), result.price());
        assertEquals("Phở bò", food.getName());
        verify(foods, never()).findById(any());
    }

    @Test void updateChecksFoodCategoryAndNameOfOtherFoods() {
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.updateFood(7L, request("Phở")));
        when(foods.findForUpdate(7L)).thenReturn(Optional.of(food(7, 25, "ACTIVE")));
        assertError(BusinessException.Type.NOT_FOUND, "CATEGORY_NOT_FOUND", () -> service.updateFood(7L, request(2L, "Phở")));
        when(categories.existsById(1L)).thenReturn(true);
        when(foods.existsByNameAndIdNot("Phở Gà", 7L)).thenReturn(true);
        assertError(BusinessException.Type.CONFLICT, "FOOD_NAME_CONFLICT", () -> service.updateFood(7L, request(" Phở Gà ")));
        assertEquals("Phở", service.updateFood(7L, request("Phở")).name());
        verify(foods, never()).findById(any());
    }

    @Test void deleteOnlyStopsSelling() {
        var food = food(7, 25, "ACTIVE");
        when(foods.findForUpdate(7L)).thenReturn(Optional.of(food));
        service.deleteFood(7L);
        assertEquals("INACTIVE", food.getStatus());
        verify(foods, never()).delete(any());
        verify(foods, never()).findById(any());
    }

    @Test void createUsesDefaultsAndChecksNameAcrossWholeMenu() {
        when(categories.existsById(1L)).thenReturn(true);
        when(foods.save(any())).thenAnswer(call -> call.getArgument(0));

        var created = service.createFood(request("  Cơm Gà "));
        assertEquals("Cơm Gà", created.name());
        assertEquals(0, created.stockQuantity());
        assertEquals("ACTIVE", created.status());
        verify(foods).existsByName("Cơm Gà");

        when(foods.existsByName("CƠM GÀ")).thenReturn(true);
        assertError(BusinessException.Type.CONFLICT, "FOOD_NAME_CONFLICT", () -> service.createFood(request("CƠM GÀ")));
    }

    @Test void missingCategoryOrFoodIsNotFound() {
        assertError(BusinessException.Type.NOT_FOUND, "CATEGORY_NOT_FOUND", () -> service.createFood(request("Phở")));
        assertError(BusinessException.Type.NOT_FOUND, "CATEGORY_NOT_FOUND", () -> service.getActiveFoods(9L));
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.getFoodById(9L));
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.deleteFood(9L));
        when(foods.findReadById(8L)).thenReturn(Optional.of(FoodDto.fromEntity(food(8, 3, "INACTIVE"))));
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.getFoodById(8L));
    }

    @Test void searchEscapesLikeWildcardsAndRejectsBadKeywords() {
        service.searchFoods(" 50%_off! ", null);
        verify(foods).searchActive("50!%!_off!!", null);
        for (String keyword : new String[]{null, " ", "x".repeat(101)}) {
            assertError(BusinessException.Type.INVALID, "VALIDATION_ERROR", () -> service.searchFoods(keyword, null));
        }
    }

    @Test void cartCanOnlyAddExistingActiveFood() {
        when(foods.findReadById(1L)).thenReturn(Optional.of(FoodDto.fromEntity(food(1, 0, "ACTIVE"))));
        when(foods.findReadById(2L)).thenReturn(Optional.of(FoodDto.fromEntity(food(2, 5, "INACTIVE"))));
        assertEquals(1L, service.getAvailableFood(1).id());
        assertError(BusinessException.Type.CONFLICT, "FOOD_UNAVAILABLE", () -> service.getAvailableFood(2));
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.getAvailableFood(3));
    }

    @Test void findByIdsReturnsDisplayInfoKeyedById() {
        when(foods.findReadByIds(List.of(1L, 2L))).thenReturn(List.of(
                FoodDto.fromEntity(food(1, 5, "ACTIVE")), FoodDto.fromEntity(food(2, 0, "INACTIVE"))));
        var result = service.findByIds(List.of(1L, 2L));
        assertEquals(2, result.size());
        assertEquals("INACTIVE", result.get(2L).status());
    }

    @Test void emptyIdsDoNotReachRepository() {
        assertTrue(service.findByIds(List.of()).isEmpty());
        verifyNoInteractions(foods, categories);
    }

    @Test void matchingFoodsProveCategoryExistsWithoutExtraQuery() {
        var expected = List.of(FoodDto.fromEntity(food(1, 0, "ACTIVE")));
        when(foods.findActive(1L)).thenReturn(expected);
        when(foods.searchActive("Phở", 1L)).thenReturn(expected);
        assertEquals(expected, service.getActiveFoods(1L));
        assertEquals(expected, service.searchFoods(" Phở ", 1L));
        verifyNoInteractions(categories);
    }

    @Test void emptyResultsStillDistinguishValidAndMissingCategories() {
        when(categories.existsById(1L)).thenReturn(true);
        assertTrue(service.getActiveFoods(1L).isEmpty());
        assertTrue(service.searchFoods("Phở", 1L).isEmpty());
        assertError(BusinessException.Type.NOT_FOUND, "CATEGORY_NOT_FOUND", () -> service.getActiveFoods(9L));
        assertError(BusinessException.Type.NOT_FOUND, "CATEGORY_NOT_FOUND", () -> service.searchFoods("Phở", 9L));
        verify(categories, times(2)).existsById(1L);
        verify(categories, times(2)).existsById(9L);
    }

    @Test void invalidSearchIsRejectedBeforeAnyDatabaseCall() {
        for (String keyword : new String[]{null, " ", "x".repeat(101)}) {
            assertError(BusinessException.Type.INVALID, "VALIDATION_ERROR", () -> service.searchFoods(keyword, 9L));
        }
        verifyNoInteractions(foods, categories);
    }

    @Test void reserveStockLocksChecksAndDecrements() {
        var food = food(1, 5, "ACTIVE");
        when(foods.findForUpdate(1L)).thenReturn(Optional.of(food));
        var snapshot = service.reserveStock(1, 5);
        assertEquals(0, food.getStockQuantity());
        assertEquals("Phở", snapshot.name());
        assertEquals(new BigDecimal("40000.00"), snapshot.price());
        assertError(BusinessException.Type.CONFLICT, "INSUFFICIENT_STOCK", () -> service.reserveStock(1, 1));
        assertEquals(0, food.getStockQuantity());

        when(foods.findForUpdate(2L)).thenReturn(Optional.of(food(2, 5, "INACTIVE")));
        assertError(BusinessException.Type.CONFLICT, "FOOD_UNAVAILABLE", () -> service.reserveStock(2, 1));
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.reserveStock(3, 1));
        verify(foods, never()).findById(any());
    }

    @Test void checkoutErrorsNameTheFood() {
        when(foods.findForUpdate(1L)).thenReturn(Optional.of(food(1, 0, "ACTIVE")));
        when(foods.findForUpdate(2L)).thenReturn(Optional.of(food(2, 5, "INACTIVE")));
        assertEquals("Món \"Phở\" không đủ tồn kho.",
                assertThrows(BusinessException.class, () -> service.reserveStock(1, 1)).getMessage());
        assertEquals("Món \"Phở\" đã ngừng bán.",
                assertThrows(BusinessException.class, () -> service.reserveStock(2, 1)).getMessage());
        verify(foods, never()).findById(any());
    }

    @Test void releaseStockLocksAndRestoresEvenForInactiveFood() {
        var food = food(2, 1, "INACTIVE");
        when(foods.findForUpdate(2L)).thenReturn(Optional.of(food));
        service.releaseStock(2, 3);
        assertEquals(4, food.getStockQuantity());
        assertError(BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> service.releaseStock(3, 1));
        verify(foods, never()).findById(any());
    }

    @Test void releaseStockRejectsOverflowWithoutChangingStock() {
        var nearLimit = food(2, Integer.MAX_VALUE - 1, "ACTIVE");
        when(foods.findForUpdate(2L)).thenReturn(Optional.of(nearLimit));
        assertError(BusinessException.Type.CONFLICT, "STOCK_OVERFLOW", () -> service.releaseStock(2, 2));
        assertEquals(Integer.MAX_VALUE - 1, nearLimit.getStockQuantity());

        var exactFit = food(3, Integer.MAX_VALUE - 2, "ACTIVE");
        when(foods.findForUpdate(3L)).thenReturn(Optional.of(exactFit));
        service.releaseStock(3, 2);
        assertEquals(Integer.MAX_VALUE, exactFit.getStockQuantity());
    }

    @Test void releaseStockRejectsNonPositiveQuantity() {
        assertError(BusinessException.Type.INVALID, "VALIDATION_ERROR", () -> service.releaseStock(2, 0));
        assertError(BusinessException.Type.INVALID, "VALIDATION_ERROR", () -> service.releaseStock(2, -1));
        verifyNoInteractions(foods);
    }
}
