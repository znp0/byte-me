package org.example.repository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.example.entity.CartItem;
import org.example.entity.Cart;
import java.util.ArrayList;
import org.springframework.transaction.annotation.Transactional;

public class CartItemUpdatesImpl implements CartItemUpdates {
    @PersistenceContext
    private EntityManager entityManager;

    @Override
    @Transactional
    public void clearItems(Cart cart) {
        // Load the target graph so separately managed children are invalidated too.
        cart.getItems().size();
        entityManager.flush();
        entityManager.createNativeQuery("DELETE FROM cart_items WHERE cart_id = :cartId")
                .setParameter("cartId", cart.getId())
                .executeUpdate();
        // Only this aggregate is detached. Pending order/stock/user state survives.
        entityManager.detach(cart);
        cart.setItems(new ArrayList<>());
    }

    @Override
    @Transactional
    public int updateQuantityForOwner(long userId, long itemId, int quantity) {
        // Preserve pending changes when joining a larger transaction.
        entityManager.flush();
        int updated = entityManager.createNativeQuery("""
                UPDATE cart_items i JOIN carts c ON c.id = i.cart_id
                SET i.quantity = :quantity
                WHERE i.id = :itemId AND c.user_id = :userId
                """)
                .setParameter("quantity", quantity)
                .setParameter("itemId", itemId)
                .setParameter("userId", userId)
                .executeUpdate();
        if (updated == 1) {
            // Refresh only a target that was already loaded; never clear unrelated entities.
            CartItem reference = entityManager.getReference(CartItem.class, itemId);
            if (entityManager.getEntityManagerFactory().getPersistenceUnitUtil().isLoaded(reference)) {
                entityManager.refresh(reference);
            }
        }
        return updated;
    }
}
