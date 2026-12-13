-- ByteMe: composite indexes for active food listing and category-scoped search (ORDER BY id).
-- ix_foods_category_status_id satisfies FK fk_foods_category via leftmost prefix category_id,
-- so the redundant single-column FK index is dropped. Neither index includes stock_quantity,
-- avoiding secondary index write overhead during checkout and cancellation stock updates.

ALTER TABLE `foods`
    ADD INDEX `ix_foods_category_status_id` (`category_id`, `status`, `id`),
    ADD INDEX `ix_foods_status_id` (`status`, `id`),
    DROP INDEX `fk_foods_category`;
