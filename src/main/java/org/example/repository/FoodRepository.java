package org.example.repository;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.example.dto.FoodDto;
import org.example.entity.Food;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface FoodRepository extends JpaRepository<Food, Long> {
    String ACTIVE = "ACTIVE";

    String READ_SELECT = """
            select new org.example.dto.FoodDto(
                f.id, f.categoryId, f.name, f.description, f.price, f.imageUrl, f.stockQuantity, f.status)
            from Food f
            """;

    // Separate listing queries avoid (:categoryId is null or ...) so MySQL uses
    // ix_foods_category_status_id or ix_foods_status_id directly in id order.
    @Query(READ_SELECT + "where f.status = :status order by f.id")
    List<FoodDto> findByStatusOrderByIdAsc(String status);

    @Query(READ_SELECT + "where f.categoryId = :categoryId and f.status = :status order by f.id")
    List<FoodDto> findByCategoryIdAndStatusOrderByIdAsc(Long categoryId, String status);

    // foods.name and foods.description use utf8mb4_0900_as_ci (case-insensitive, accent-sensitive),
    // so LIKE matches case-insensitively without per-row LOWER() allocations.
    @Query(READ_SELECT + """
            where f.status = 'ACTIVE'
              and (f.name like :pattern escape '!' or f.description like :pattern escape '!')
            order by f.id""")
    List<FoodDto> searchAllActive(String pattern);

    @Query(READ_SELECT + """
            where f.categoryId = :categoryId and f.status = 'ACTIVE'
              and (f.name like :pattern escape '!' or f.description like :pattern escape '!')
            order by f.id""")
    List<FoodDto> searchActiveByCategory(Long categoryId, String pattern);

    default List<FoodDto> findActive(Long categoryId) {
        return categoryId == null
                ? findByStatusOrderByIdAsc(ACTIVE)
                : findByCategoryIdAndStatusOrderByIdAsc(categoryId, ACTIVE);
    }

    default List<FoodDto> searchActive(String keyword, Long categoryId) {
        String pattern = "%" + keyword + "%";
        return categoryId == null
                ? searchAllActive(pattern)
                : searchActiveByCategory(categoryId, pattern);
    }

    // No status filter: cart writes need to distinguish missing from unavailable food.
    @Query(READ_SELECT + "where f.id = :id")
    Optional<FoodDto> findReadById(long id);

    @Query(READ_SELECT + "where f.id in :ids")
    List<FoodDto> findReadByIds(Collection<Long> ids);

    // SELECT ... FOR UPDATE: serialize concurrent stock updates and admin edits on the same food.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from Food f where f.id = :id")
    Optional<Food> findForUpdate(long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from Food f where f.id in :ids order by f.id")
    List<Food> findAllForUpdate(Collection<Long> ids);

    boolean existsByName(String name);

    boolean existsByNameAndIdNot(String name, Long id);
}
