-- ByteMe: composite indexes for paginated order listing and counts (ORDER BY created_at DESC, id DESC).
-- ix_orders_user_created satisfies FK fk_orders_user via leftmost prefix user_id, so the redundant single-column index is dropped.

ALTER TABLE `orders`
    ADD INDEX `ix_orders_user_created` (`user_id`, `created_at` DESC, `id` DESC),
    ADD INDEX `ix_orders_status_created` (`status`, `created_at` DESC, `id` DESC),
    DROP INDEX `fk_orders_user`;
