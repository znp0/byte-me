package org.example.service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.LinkedHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.example.common.BusinessException;
import org.example.dto.FoodDto;
import org.example.dto.FoodRequest;
import org.example.entity.Food;
import org.example.repository.CategoryRepository;
import org.example.repository.FoodRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class FoodService {

    private static final String ACTIVE = "ACTIVE";

    private final FoodRepository foodRepository;
    private final CategoryRepository categoryRepository;

    @Transactional(readOnly = true)
    public List<FoodDto> getActiveFoods(Long categoryId) {
        List<FoodDto> foods = foodRepository.findActive(categoryId);
        // A matching food proves the category exists through the foods.category_id FK.
        if (foods.isEmpty() && categoryId != null)
            requireCategory(categoryId);
        return foods;
    }

    @Transactional(readOnly = true)
    public FoodDto getFoodById(Long id) {
        FoodDto food = findFood(id);
        if (!ACTIVE.equals(food.status())) {
            throw foodNotFound();
        }
        return food;
    }

    @Transactional(readOnly = true)
    public List<FoodDto> searchFoods(String keyword, Long categoryId) {
        if (keyword == null || keyword.trim().isEmpty() || keyword.trim().length() > 100) {
            throw BusinessException.invalid("VALIDATION_ERROR", "Từ khóa phải có từ 1 đến 100 ký tự.");
        }

        List<FoodDto> foods = foodRepository.searchActive(escapeLike(keyword.trim()), categoryId);
        if (foods.isEmpty() && categoryId != null)
            requireCategory(categoryId);
        return foods;
    }

    @Transactional
    public FoodDto createFood(FoodRequest request) {
        requireCategory(request.categoryId());

        String name = request.name().trim();
        if (foodRepository.existsByName(name)) {
            throw duplicateName();
        }

        Food food = Food.builder()
                .categoryId(request.categoryId())
                .name(name)
                .description(request.description())
                .price(request.price())
                .imageUrl(request.imageUrl())
                .stockQuantity(request.stockQuantity() != null ? request.stockQuantity() : 0)
                .status(request.status() != null ? request.status() : ACTIVE)
                .build();
        return FoodDto.fromEntity(foodRepository.save(food));
    }

    @Transactional
    public FoodDto updateFood(Long id, FoodRequest request) {
        Food food = lockFood(id);
        requireCategory(request.categoryId());

        String name = request.name().trim();
        if (foodRepository.existsByNameAndIdNot(name, id)) {
            throw duplicateName();
        }

        food.setCategoryId(request.categoryId());
        food.setName(name);
        food.setDescription(request.description());
        food.setPrice(request.price());
        food.setImageUrl(request.imageUrl());
        if (request.stockQuantity() != null)
            food.setStockQuantity(request.stockQuantity());
        if (request.status() != null)
            food.setStatus(request.status());
        return FoodDto.fromEntity(food);
    }

    @Transactional
    public void deleteFood(Long id) {
        lockFood(id).setStatus("INACTIVE");
    }

    @Transactional(readOnly = true)
    public FoodDto getAvailableFood(long id) {
        FoodDto food = findFood(id);
        if (!ACTIVE.equals(food.status())) {
            throw foodUnavailable(food.name());
        }
        return food;
    }

    @Transactional(readOnly = true)
    public Map<Long, FoodDto> findByIds(Collection<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return foodRepository.findReadByIds(ids).stream()
                .collect(Collectors.toMap(FoodDto::id, Function.identity()));
    }

    @Transactional
    public FoodDto reserveStock(long id, int quantity) {
        return reserveLockedFood(lockFood(id), quantity);
    }

    @Transactional
    public Map<Long, FoodDto> reserveStock(Map<Long, Integer> quantities) {
        if (quantities.isEmpty()) {
            return Map.of();
        }
        var sorted = new TreeMap<>(quantities);
        Map<Long, Food> locked = foodRepository.findAllForUpdate(List.copyOf(sorted.keySet())).stream()
                .collect(Collectors.toMap(Food::getId, Function.identity()));
        Map<Long, FoodDto> reserved = new LinkedHashMap<>();
        sorted.forEach((id, quantity) -> {
            Food food = locked.get(id);
            if (food == null) {
                throw foodNotFound();
            }
            reserved.put(id, reserveLockedFood(food, quantity));
        });
        return reserved;
    }

    private static FoodDto reserveLockedFood(Food food, int quantity) {
        requireActive(food);
        if (food.getStockQuantity() < quantity) {
            throw BusinessException.conflict("INSUFFICIENT_STOCK", "Món \"" + food.getName() + "\" không đủ tồn kho.");
        }
        food.setStockQuantity(food.getStockQuantity() - quantity);
        return FoodDto.fromEntity(food);
    }

    @Transactional
    public void releaseStock(long id, int quantity) {
        if (quantity <= 0) {
            throw BusinessException.invalid("VALIDATION_ERROR", "Số lượng hoàn kho phải lớn hơn 0.");
        }
        Food food = lockFood(id);
        try {
            food.setStockQuantity(Math.addExact(food.getStockQuantity(), quantity));
        } catch (ArithmeticException error) {
            throw BusinessException.conflict("STOCK_OVERFLOW",
                    "Không thể hoàn tồn kho cho món \"" + food.getName() + "\" vì vượt quá giới hạn số lượng.");
        }
    }

    private FoodDto findFood(long id) {
        return foodRepository.findReadById(id).orElseThrow(FoodService::foodNotFound);
    }

    private Food lockFood(long id) {
        return foodRepository.findForUpdate(id).orElseThrow(FoodService::foodNotFound);
    }

    private void requireCategory(Long categoryId) {
        if (!categoryRepository.existsById(categoryId)) {
            throw BusinessException.notFound("CATEGORY_NOT_FOUND", "Không tìm thấy danh mục.");
        }
    }

    private static void requireActive(Food food) {
        if (!ACTIVE.equals(food.getStatus())) {
            throw foodUnavailable(food.getName());
        }
    }

    private static BusinessException foodUnavailable(String name) {
        return BusinessException.conflict("FOOD_UNAVAILABLE", "Món \"" + name + "\" đã ngừng bán.");
    }

    private static BusinessException foodNotFound() {
        return BusinessException.notFound("FOOD_NOT_FOUND", "Không tìm thấy món ăn.");
    }

    private static BusinessException duplicateName() {
        return BusinessException.conflict("FOOD_NAME_CONFLICT", "Tên món ăn đã tồn tại trong thực đơn.");
    }

    private static String escapeLike(String keyword) {
        return keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
