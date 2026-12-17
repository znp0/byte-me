package org.example.repository;

import org.example.entity.Cart;

public interface CartItemUpdates {
    // The caller holds the owner lock shared by every cart mutation and checkout.
    int updateQuantityForOwner(long userId, long itemId, int quantity);

    void clearItems(Cart cart);
}
