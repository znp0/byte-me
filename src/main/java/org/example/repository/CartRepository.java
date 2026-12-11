package org.example.repository;

import jakarta.persistence.LockModeType;
import org.example.entity.Cart;
import org.example.entity.User;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface CartRepository extends JpaRepository<Cart, Long> {
    Optional<Cart> findByUserId(Long userId);

    // The owner row exists even before the customer's first cart is created.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :userId")
    Optional<User> lockOwner(long userId);

    default Optional<Cart> findForUpdate(long userId) {
        return lockOwner(userId).flatMap(owner -> findByUserId(owner.getId()));
    }

    default void saveChanges(Cart cart) {
        saveAndFlush(cart);
    }
}
