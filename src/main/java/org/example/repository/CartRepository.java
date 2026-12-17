package org.example.repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.example.dto.CartDto;
import org.example.entity.Cart;
import org.example.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface CartRepository extends JpaRepository<Cart, Long> {
    Optional<Cart> findByUserId(Long userId);

    // LEFT JOIN preserves an existing empty cart; no status filter: inactive food stays visible.
    @Query("""
            select new org.example.repository.CartReadRow(
                c.id, c.userId, i.id, i.quantity,
                f.id, f.categoryId, f.name, f.description, f.price, f.imageUrl, f.stockQuantity, f.status)
            from Cart c left join c.items i left join Food f on f.id = i.foodId
            where c.userId = :userId
            order by i.id""")
    List<CartReadRow> findReadRows(long userId);

    default CartDto readCart(long userId) {
        List<CartReadRow> rows = findReadRows(userId);
        if (rows.isEmpty()) {
            return new CartDto(null, userId, List.of());
        }
        return new CartDto(rows.getFirst().cartId(), userId,
                rows.stream().filter(row -> row.itemId() != null).map(CartReadRow::toItemDto).toList());
    }

    // The owner row exists even before the customer's first cart is created.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :userId")
    Optional<User> lockOwner(long userId);

    // Quantity updates need the same row lock, without hydrating the owner's credentials.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u.id from User u where u.id = :userId")
    Optional<Long> lockOwnerId(long userId);

    default Optional<Cart> findForUpdate(long userId) {
        return lockOwner(userId).flatMap(owner -> findByUserId(owner.getId()));
    }
}
