package org.example.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.example.entity.Order;
import org.example.entity.OrderStatus;
import org.example.entity.OrderType;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import jakarta.persistence.LockModeType;

public interface OrderRepository extends JpaRepository<Order, Long> {
    // SELECT ... FOR UPDATE: serialize concurrent cancel/confirm/status updates on
    // the same order.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> lockById(Long id);

    // Null owner or type disables that filter.
    String FILTER = """
            from Order o
            where (:userId is null or o.userId = :userId)
              and (:type is null or o.orderType = :type)
              and o.status in :statuses
            """;

    @Query("select o " + FILTER + " order by o.createdAt desc, o.id desc")
    List<Order> search(Long userId, Collection<OrderStatus> statuses, OrderType type, Pageable pageable);

    @Query("select count(o) " + FILTER)
    long countMatching(Long userId, Collection<OrderStatus> statuses, OrderType type);

    default List<Order> findPage(Long userId, Collection<OrderStatus> statuses, OrderType type, int page, int size) {
        return search(userId, statuses, type, PageRequest.of(page, size));
    }
}
