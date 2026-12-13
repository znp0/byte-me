package org.example.repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.example.entity.Food;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface FoodRepository extends JpaRepository<Food, Long> {
    String ACTIVE = "ACTIVE";

    // Derived listing queries avoid (:categoryId is null or ...) so MySQL uses
    // ix_foods_category_status_id or ix_foods_status_id directly in id order.
    List<Food> findByStatusOrderByIdAsc(String status);

    List<Food> findByCategoryIdAndStatusOrderByIdAsc(Long categoryId, String status);

    // foods.name and foods.description use utf8mb4_0900_as_ci (case-insensitive, accent-sensitive),
    // so LIKE matches case-insensitively without per-row LOWER() allocations.
    @Query("""
            select f from Food f
            where f.status = 'ACTIVE'
              and (f.name like :pattern escape '!' or f.description like :pattern escape '!')
            order by f.id""")
    List<Food> searchAllActive(String pattern);

    @Query("""
            select f from Food f
            where f.categoryId = :categoryId and f.status = 'ACTIVE'
              and (f.name like :pattern escape '!' or f.description like :pattern escape '!')
            order by f.id""")
    List<Food> searchActiveByCategory(Long categoryId, String pattern);

    default List<Food> findActive(Long categoryId) {
        return categoryId == null
                ? findByStatusOrderByIdAsc(ACTIVE)
                : findByCategoryIdAndStatusOrderByIdAsc(categoryId, ACTIVE);
    }

    default List<Food> searchActive(String keyword, Long categoryId) {
        String pattern = "%" + keyword + "%";
        return categoryId == null
                ? searchAllActive(pattern)
                : searchActiveByCategory(categoryId, pattern);
    }

    // SELECT ... FOR UPDATE: serialize concurrent stock updates and admin edits on the same food.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from Food f where f.id = :id")
    Optional<Food> findForUpdate(long id);

    boolean existsByName(String name);

    boolean existsByNameAndIdNot(String name, Long id);
}
