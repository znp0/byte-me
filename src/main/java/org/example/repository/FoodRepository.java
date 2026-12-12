package org.example.repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.example.entity.Food;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface FoodRepository extends JpaRepository<Food, Long> {
    @Query("""
            select f from Food f
            where f.status = 'ACTIVE' and (:categoryId is null or f.categoryId = :categoryId)
            order by f.id""")
    List<Food> findActive(Long categoryId);

    @Query("""
            select f from Food f
            where f.status = 'ACTIVE' and (:categoryId is null or f.categoryId = :categoryId)
              and (lower(f.name) like lower(concat('%', :keyword, '%')) escape '!'
                   or lower(f.description) like lower(concat('%', :keyword, '%')) escape '!')
            order by f.id""")
    List<Food> searchActive(String keyword, Long categoryId);

    // SELECT ... FOR UPDATE: serialize concurrent stock updates and admin edits on the same food.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from Food f where f.id = :id")
    Optional<Food> findForUpdate(long id);

    boolean existsByName(String name);

    boolean existsByNameAndIdNot(String name, Long id);
}
