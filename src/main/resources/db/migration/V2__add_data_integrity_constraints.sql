-- ByteMe: enforce domain and numeric integrity CHECK constraints in MySQL 8.4.
-- Applied on both fresh installs (after V1) and existing Phase 1 databases (after baseline V1).

ALTER TABLE `categories`
    ADD CONSTRAINT `ck_categories_name` CHECK (CHAR_LENGTH(TRIM(`name`)) > 0);

ALTER TABLE `foods`
    ADD CONSTRAINT `ck_foods_name` CHECK (CHAR_LENGTH(TRIM(`name`)) > 0),
    ADD CONSTRAINT `ck_foods_price` CHECK (`price` > 0),
    ADD CONSTRAINT `ck_foods_stock` CHECK (`stock_quantity` >= 0),
    ADD CONSTRAINT `ck_foods_status` CHECK (`status` IN ('ACTIVE', 'INACTIVE'));

ALTER TABLE `cart_items`
    ADD CONSTRAINT `ck_cart_items_quantity` CHECK (`quantity` > 0);

ALTER TABLE `orders`
    ADD CONSTRAINT `ck_orders_status` CHECK (`status` IN ('PENDING', 'CONFIRMED', 'PROCESSING', 'SHIPPING', 'COMPLETED', 'CANCELLED')),
    ADD CONSTRAINT `ck_orders_type` CHECK (`order_type` IN ('DINE_IN', 'DELIVERY')),
    ADD CONSTRAINT `ck_orders_payment_method` CHECK (`payment_method` IN ('CASH', 'COD', 'BANK_TRANSFER')),
    ADD CONSTRAINT `ck_orders_type_status` CHECK (`order_type` <> 'DINE_IN' OR `status` <> 'SHIPPING'),
    ADD CONSTRAINT `ck_orders_type_payment` CHECK (
        `payment_method` = 'BANK_TRANSFER'
        OR (`order_type` = 'DINE_IN' AND `payment_method` = 'CASH')
        OR (`order_type` = 'DELIVERY' AND `payment_method` = 'COD')
    ),
    ADD CONSTRAINT `ck_orders_fulfillment` CHECK (
        (`order_type` = 'DELIVERY'
         AND `table_number` IS NULL
         AND `recipient_name` IS NOT NULL AND CHAR_LENGTH(TRIM(`recipient_name`)) > 0
         AND `shipping_phone` IS NOT NULL AND CHAR_LENGTH(TRIM(`shipping_phone`)) > 0
         AND `shipping_address` IS NOT NULL AND CHAR_LENGTH(TRIM(`shipping_address`)) > 0)
        OR
        (`order_type` = 'DINE_IN'
         AND `table_number` IS NOT NULL AND CHAR_LENGTH(TRIM(`table_number`)) > 0
         AND `recipient_name` IS NULL
         AND `shipping_phone` IS NULL
         AND `shipping_address` IS NULL)
    ),
    ADD CONSTRAINT `ck_orders_confirmation_pair` CHECK (
        (`confirmed_by` IS NULL AND `confirmed_at` IS NULL)
        OR (`confirmed_by` IS NOT NULL AND `confirmed_at` IS NOT NULL)
    ),
    ADD CONSTRAINT `ck_orders_terminal_timestamps` CHECK (`cancelled_at` IS NULL OR `completed_at` IS NULL),
    ADD CONSTRAINT `ck_orders_status_timestamps` CHECK (
        (`status` = 'PENDING'
         AND `confirmed_by` IS NULL AND `confirmed_at` IS NULL
         AND `cancelled_at` IS NULL AND `completed_at` IS NULL)
        OR (`status` IN ('CONFIRMED', 'PROCESSING', 'SHIPPING')
            AND `confirmed_by` IS NOT NULL AND `confirmed_at` IS NOT NULL
            AND `cancelled_at` IS NULL AND `completed_at` IS NULL)
        OR (`status` = 'COMPLETED'
            AND `confirmed_by` IS NOT NULL AND `confirmed_at` IS NOT NULL
            AND `cancelled_at` IS NULL AND `completed_at` IS NOT NULL)
        OR (`status` = 'CANCELLED'
            AND `cancelled_at` IS NOT NULL AND `completed_at` IS NULL)
    );

ALTER TABLE `order_items`
    ADD CONSTRAINT `ck_order_items_name` CHECK (CHAR_LENGTH(TRIM(`food_name`)) > 0),
    ADD CONSTRAINT `ck_order_items_price` CHECK (`unit_price` > 0),
    ADD CONSTRAINT `ck_order_items_quantity` CHECK (`quantity` > 0);
