package org.example.repository;

import java.util.Collection;
import java.util.EnumSet;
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

    // Derived queries avoid (? IS NULL OR ...) catch-all predicates so MySQL can use
    // ix_orders_user_created and ix_orders_status_created directly for sorting and covering counts.
    List<Order> findByUserIdOrderByCreatedAtDescIdDesc(Long userId, Pageable pageable);

    List<Order> findByUserIdAndOrderTypeOrderByCreatedAtDescIdDesc(Long userId, OrderType orderType, Pageable pageable);

    List<Order> findByUserIdAndStatusOrderByCreatedAtDescIdDesc(Long userId, OrderStatus status, Pageable pageable);

    List<Order> findByUserIdAndStatusAndOrderTypeOrderByCreatedAtDescIdDesc(Long userId, OrderStatus status,
            OrderType orderType, Pageable pageable);

    List<Order> findByUserIdAndStatusInOrderByCreatedAtDescIdDesc(Long userId, Collection<OrderStatus> statuses,
            Pageable pageable);

    List<Order> findByUserIdAndStatusInAndOrderTypeOrderByCreatedAtDescIdDesc(Long userId,
            Collection<OrderStatus> statuses, OrderType orderType, Pageable pageable);

    List<Order> findByStatusOrderByCreatedAtDescIdDesc(OrderStatus status, Pageable pageable);

    List<Order> findByStatusAndOrderTypeOrderByCreatedAtDescIdDesc(OrderStatus status, OrderType orderType,
            Pageable pageable);

    List<Order> findByStatusInOrderByCreatedAtDescIdDesc(Collection<OrderStatus> statuses, Pageable pageable);

    List<Order> findByStatusInAndOrderTypeOrderByCreatedAtDescIdDesc(Collection<OrderStatus> statuses,
            OrderType orderType, Pageable pageable);

    List<Order> findByOrderTypeOrderByCreatedAtDescIdDesc(OrderType orderType, Pageable pageable);

    List<Order> findAllByOrderByCreatedAtDescIdDesc(Pageable pageable);

    long countByUserId(Long userId);

    long countByUserIdAndOrderType(Long userId, OrderType orderType);

    long countByUserIdAndStatus(Long userId, OrderStatus status);

    long countByUserIdAndStatusAndOrderType(Long userId, OrderStatus status, OrderType orderType);

    long countByUserIdAndStatusIn(Long userId, Collection<OrderStatus> statuses);

    long countByUserIdAndStatusInAndOrderType(Long userId, Collection<OrderStatus> statuses, OrderType orderType);

    long countByStatus(OrderStatus status);

    long countByStatusAndOrderType(OrderStatus status, OrderType orderType);

    long countByStatusIn(Collection<OrderStatus> statuses);

    long countByStatusInAndOrderType(Collection<OrderStatus> statuses, OrderType orderType);

    long countByOrderType(OrderType orderType);

    default List<Order> findPage(Long userId, Collection<OrderStatus> statuses, OrderType type, int page, int size) {
        if (statuses == null || statuses.isEmpty()) {
            return List.of();
        }
        EnumSet<OrderStatus> uniqueStatuses = EnumSet.copyOf(statuses);
        boolean allStatuses = uniqueStatuses.size() == OrderStatus.values().length;
        OrderStatus singleStatus = uniqueStatuses.size() == 1 ? uniqueStatuses.iterator().next() : null;
        Pageable pageable = PageRequest.of(page, size);

        if (userId != null) {
            if (allStatuses) {
                return type == null
                        ? findByUserIdOrderByCreatedAtDescIdDesc(userId, pageable)
                        : findByUserIdAndOrderTypeOrderByCreatedAtDescIdDesc(userId, type, pageable);
            }
            if (singleStatus != null) {
                return type == null
                        ? findByUserIdAndStatusOrderByCreatedAtDescIdDesc(userId, singleStatus, pageable)
                        : findByUserIdAndStatusAndOrderTypeOrderByCreatedAtDescIdDesc(userId, singleStatus, type,
                                pageable);
            }
            return type == null
                    ? findByUserIdAndStatusInOrderByCreatedAtDescIdDesc(userId, uniqueStatuses, pageable)
                    : findByUserIdAndStatusInAndOrderTypeOrderByCreatedAtDescIdDesc(userId, uniqueStatuses, type,
                            pageable);
        }

        if (allStatuses) {
            return type == null
                    ? findAllByOrderByCreatedAtDescIdDesc(pageable)
                    : findByOrderTypeOrderByCreatedAtDescIdDesc(type, pageable);
        }
        if (singleStatus != null) {
            return type == null
                    ? findByStatusOrderByCreatedAtDescIdDesc(singleStatus, pageable)
                    : findByStatusAndOrderTypeOrderByCreatedAtDescIdDesc(singleStatus, type, pageable);
        }
        return type == null
                ? findByStatusInOrderByCreatedAtDescIdDesc(uniqueStatuses, pageable)
                : findByStatusInAndOrderTypeOrderByCreatedAtDescIdDesc(uniqueStatuses, type, pageable);
    }

    default long countMatching(Long userId, Collection<OrderStatus> statuses, OrderType type) {
        if (statuses == null || statuses.isEmpty()) {
            return 0L;
        }
        EnumSet<OrderStatus> uniqueStatuses = EnumSet.copyOf(statuses);
        boolean allStatuses = uniqueStatuses.size() == OrderStatus.values().length;
        OrderStatus singleStatus = uniqueStatuses.size() == 1 ? uniqueStatuses.iterator().next() : null;

        if (userId != null) {
            if (allStatuses) {
                return type == null ? countByUserId(userId) : countByUserIdAndOrderType(userId, type);
            }
            if (singleStatus != null) {
                return type == null
                        ? countByUserIdAndStatus(userId, singleStatus)
                        : countByUserIdAndStatusAndOrderType(userId, singleStatus, type);
            }
            return type == null
                    ? countByUserIdAndStatusIn(userId, uniqueStatuses)
                    : countByUserIdAndStatusInAndOrderType(userId, uniqueStatuses, type);
        }

        if (allStatuses) {
            return type == null ? count() : countByOrderType(type);
        }
        if (singleStatus != null) {
            return type == null ? countByStatus(singleStatus) : countByStatusAndOrderType(singleStatus, type);
        }
        return type == null ? countByStatusIn(uniqueStatuses) : countByStatusInAndOrderType(uniqueStatuses, type);
    }
}
