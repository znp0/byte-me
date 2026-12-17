package org.example;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.example.OrderServiceTest.CUSTOMER;
import static org.example.OrderServiceTest.EMPLOYEE;
import static org.example.OrderServiceTest.assertCode;
import static org.example.OrderServiceTest.dineIn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.example.common.BusinessException;
import org.example.dto.AddToCartRequest;
import org.example.dto.CreateOrderRequest;
import org.example.dto.UpdateCartItemRequest;
import org.example.entity.Order;
import org.example.entity.OrderStatus;
import org.example.entity.OrderType;
import org.example.entity.PaymentMethod;
import org.example.repository.OrderRepository;
import org.example.service.CartService;
import org.example.service.FoodService;
import org.example.service.OrderService;
import org.example.service.TokenIssuer;
import org.example.shared.api.AuthenticatedUser;
import org.example.shared.api.Role;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.session.events.log=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class OrderIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("order_integration");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        TestAuthKeys.register(properties);
    }

    JdbcTemplate db;
    @Autowired
    OrderService service;
    @Autowired
    OrderRepository orderRepository;
    @Autowired
    FoodService foodService;
    @Autowired
    TransactionTemplate transactions;
    @MockitoSpyBean
    CartService carts;

    @BeforeEach
    void seed() {
        // Fixture writes and assertions use independent, autocommit connections.
        db = new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        for (String table : List.of("order_items", "orders", "cart_items", "carts", "foods", "categories", "users"))
            db.update("DELETE FROM " + table);
        new ResourceDatabasePopulator(new ClassPathResource("db/seed.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
    }

    @Test
    void swaggerUsesGeneratedApiDocs(@Autowired MockMvc http) throws Exception {
        for (String page : List.of("index.html", "oauth2-redirect.html")) {
            http.perform(get("/swagger-ui/" + page))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Content-Security-Policy",
                            org.hamcrest.Matchers.containsString("script-src 'self'")));
        }
        http.perform(get("/v3/api-docs/swagger-config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("/v3/api-docs"));
        http.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/auth/register'].post.responses['201']").exists())
                .andExpect(jsonPath("$.paths['/api/foods'].get.security").doesNotExist())
                .andExpect(jsonPath("$.paths['/api/foods'].post.security[0].bearerAuth").isArray())
                .andExpect(jsonPath("$.paths['/api/cart'].get.security[0].bearerAuth").isArray())
                .andExpect(jsonPath("$.paths['/api/orders'].get.security[0].bearerAuth").isArray())
                .andExpect(jsonPath("$.components.schemas.OrderPage.required").value(
                        org.hamcrest.Matchers.hasItems("content", "totalElements")));
        http.perform(get("/v3/api-docs.yaml")).andExpect(status().isOk());
        http.perform(get("/openapi.yaml"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl("/v3/api-docs.yaml"));
    }

    @Test
    void customerCannotEditAnotherCartEvenWithSpoofedOwner(
            @Autowired MockMvc http, @Autowired TokenIssuer tokens) throws Exception {
        String bearer = "Bearer " + tokens.issue(new AuthenticatedUser("5", Role.CUSTOMER)).value();
        for (var request : List.of(put("/api/cart/items/1").contentType("application/json")
                .content("{\"quantity\":7}"), delete("/api/cart/items/1"))) {
            http.perform(request.header("Authorization", bearer).header("X-User-Id", "4"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("CART_ITEM_NOT_FOUND"));
        }
        assertEquals(2, db.queryForObject("SELECT quantity FROM cart_items WHERE id = 1", Integer.class));
    }

    @Test
    void customerOrderResponsesMatchOpenApiAndProtectOtherOwners(
            @Autowired MockMvc http, @Autowired TokenIssuer tokens) throws Exception {
        var contract = OpenApiContract.from(http);
        String bearer = "Bearer " + tokens.issue(new AuthenticatedUser("4", Role.CUSTOMER)).value();

        http.perform(get("/api/orders?page=0&size=2").header("Authorization", bearer))
                .andExpect(status().isOk())
                .andExpect(contract)
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[*].userId").value(org.hamcrest.Matchers.contains(4, 4)))
                .andExpect(jsonPath("$.totalElements").value(3));

        // Order 1008 is pending, but belongs to customer 5.
        for (var request : List.of(get("/api/orders/1008"), delete("/api/orders/1008"))) {
            http.perform(request.header("Authorization", bearer))
                    .andExpect(status().isForbidden())
                    .andExpect(contract)
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }
        assertEquals("PENDING", db.queryForObject("SELECT status FROM orders WHERE id = 1008", String.class));

        http.perform(delete("/api/orders/1004").header("Authorization", bearer))
                .andExpect(status().isConflict())
                .andExpect(contract)
                .andExpect(jsonPath("$.code").value("INVALID_ORDER_TRANSITION"));
    }

    @Test void orderListQueryCountIsBounded(@Autowired EntityManagerFactory factory) {
        db.update("""
                INSERT INTO orders (id, user_id, status, order_type, table_number, payment_method, created_at)
                WITH RECURSIVE numbers(n) AS (
                    SELECT 1 UNION ALL SELECT n + 1 FROM numbers WHERE n < 100
                )
                SELECT 2000 + n, 6, 'PENDING', 'DINE_IN', 'A1', 'CASH', '2030-01-01' FROM numbers
                """);
        db.update("""
                INSERT INTO order_items (order_id, food_id, food_name, unit_price, quantity)
                SELECT id, 2, 'Tea', 10, id - 2000 FROM orders WHERE id BETWEEN 2001 AND 2100
                """);
        db.update("""
                INSERT INTO order_items (order_id, food_id, food_name, unit_price, quantity)
                SELECT id, 1, 'Coffee', 15, 1 FROM orders WHERE id BETWEEN 2001 AND 2100
                """);

        // MySQL 8.4 at fb9ed58 issued 3, 22 and 102 statements for these page sizes.
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        for (int size : List.of(1, 20, 100)) {
            long before = statistics.getPrepareStatementCount();
            var page = service.list(6, Role.CUSTOMER, null, null, 0, size);
            long statements = statistics.getPrepareStatementCount() - before;
            assertEquals(3, statements, "SQL count for page size " + size);
            assertEquals(size, page.content().size());
            for (int index = 0; index < size; index++) {
                var order = page.content().get(index);
                assertEquals(2100L - index, order.id());
                assertEquals(List.of(2L, 1L), order.items().stream().map(item -> item.foodId()).toList());
                assertEquals(BigDecimal.valueOf((100 - index) * 10L + 15).setScale(2), order.totalAmount());
            }
        }
        long before = statistics.getPrepareStatementCount();
        assertTrue(service.list(6, Role.CUSTOMER, null, null, 2, 100).content().isEmpty());
        assertEquals(2, statistics.getPrepareStatementCount() - before);
    }

    @Test void orderListUsesCompositeIndexesAndPreservesFilteringAndOrdering(@Autowired EntityManagerFactory factory) {
        db.update("""
                INSERT INTO orders (
                    id, user_id, status, order_type, table_number,
                    recipient_name, shipping_phone, shipping_address, payment_method,
                    confirmed_by, confirmed_at, cancelled_at, completed_at, created_at, updated_at
                )
                WITH RECURSIVE
                    a(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM a WHERE n < 79),
                    b(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM b WHERE n < 50),
                    seq AS (SELECT a.n * 50 + b.n AS n FROM a CROSS JOIN b)
                SELECT
                    3000 + n,
                    CASE WHEN n % 11 = 0 THEN 4 WHEN n % 2 = 0 THEN 5 ELSE 6 END,
                    CASE
                        WHEN n > 3950 THEN 'PENDING'
                        WHEN n > 3900 THEN 'CONFIRMED'
                        WHEN n > 3850 THEN 'PROCESSING'
                        WHEN n > 3800 THEN 'SHIPPING'
                        WHEN n % 9 = 0 THEN 'CANCELLED'
                        ELSE 'COMPLETED'
                    END,
                    CASE WHEN n > 3800 AND n <= 3850 THEN 'DELIVERY' WHEN n % 2 = 0 THEN 'DELIVERY' ELSE 'DINE_IN' END,
                    CASE WHEN (n > 3800 AND n <= 3850) OR n % 2 = 0 THEN NULL ELSE CONCAT('B', LPAD(1 + (n % 20), 2, '0')) END,
                    CASE WHEN (n > 3800 AND n <= 3850) OR n % 2 = 0 THEN CONCAT('Recipient ', n) ELSE NULL END,
                    CASE WHEN (n > 3800 AND n <= 3850) OR n % 2 = 0 THEN CONCAT('09', LPAD(n, 8, '0')) ELSE NULL END,
                    CASE WHEN (n > 3800 AND n <= 3850) OR n % 2 = 0 THEN CONCAT('Address ', n) ELSE NULL END,
                    CASE WHEN (n > 3800 AND n <= 3850) OR n % 2 = 0 THEN 'COD' ELSE 'CASH' END,
                    CASE WHEN n > 3950 OR (n <= 3800 AND n % 9 = 0) THEN NULL ELSE 2 END,
                    CASE WHEN n > 3950 OR (n <= 3800 AND n % 9 = 0) THEN NULL ELSE TIMESTAMPADD(SECOND, n * 60 + 10, '2026-01-01 00:00:00') END,
                    CASE WHEN n <= 3800 AND n % 9 = 0 THEN TIMESTAMPADD(SECOND, n * 60 + 20, '2026-01-01 00:00:00') ELSE NULL END,
                    CASE WHEN n <= 3800 AND n % 9 <> 0 THEN TIMESTAMPADD(SECOND, n * 60 + 30, '2026-01-01 00:00:00') ELSE NULL END,
                    TIMESTAMPADD(SECOND, n * 60, '2026-01-01 00:00:00'),
                    TIMESTAMPADD(SECOND, n * 60 + 30, '2026-01-01 00:00:00')
                FROM seq
                """);
        db.execute("ANALYZE TABLE orders");

        var statistics = factory.unwrap(SessionFactory.class).getStatistics();

        // 1. Customer unfiltered listing: scoped to owner, ordered newest-first, bounded SQL count.
        assertOrderPageMatchesSql(statistics, CUSTOMER, Role.CUSTOMER, null, null, 20,
                "SELECT id FROM orders WHERE user_id = 4 ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = 4", Long.class));

        // 2. Customer + status and Customer + orderType filters.
        assertOrderPageMatchesSql(statistics, CUSTOMER, Role.CUSTOMER, OrderStatus.COMPLETED, null, 20,
                "SELECT id FROM orders WHERE user_id = 4 AND status = 'COMPLETED' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = 4 AND status = 'COMPLETED'", Long.class));
        assertOrderPageMatchesSql(statistics, CUSTOMER, Role.CUSTOMER, OrderStatus.PENDING, null, 20,
                "SELECT id FROM orders WHERE user_id = 4 AND status = 'PENDING' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = 4 AND status = 'PENDING'", Long.class));
        assertOrderPageMatchesSql(statistics, CUSTOMER, Role.CUSTOMER, null, OrderType.DELIVERY, 20,
                "SELECT id FROM orders WHERE user_id = 4 AND order_type = 'DELIVERY' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = 4 AND order_type = 'DELIVERY'", Long.class));
        assertOrderPageMatchesSql(statistics, CUSTOMER, Role.CUSTOMER, OrderStatus.COMPLETED, OrderType.DELIVERY, 20,
                "SELECT id FROM orders WHERE user_id = 4 AND status = 'COMPLETED' AND order_type = 'DELIVERY' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = 4 AND status = 'COMPLETED' AND order_type = 'DELIVERY'", Long.class));

        // 3. Employee default active queue, single status, and combined filters.
        assertOrderPageMatchesSql(statistics, EMPLOYEE, Role.EMPLOYEE, null, null, 20,
                "SELECT id FROM orders WHERE status IN ('PENDING','CONFIRMED','PROCESSING','SHIPPING') ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE status IN ('PENDING','CONFIRMED','PROCESSING','SHIPPING')", Long.class));
        assertOrderPageMatchesSql(statistics, EMPLOYEE, Role.EMPLOYEE, OrderStatus.PENDING, null, 20,
                "SELECT id FROM orders WHERE status = 'PENDING' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE status = 'PENDING'", Long.class));
        assertOrderPageMatchesSql(statistics, EMPLOYEE, Role.EMPLOYEE, OrderStatus.COMPLETED, null, 20,
                "SELECT id FROM orders WHERE status = 'COMPLETED' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE status = 'COMPLETED'", Long.class));
        assertOrderPageMatchesSql(statistics, EMPLOYEE, Role.EMPLOYEE, null, OrderType.DELIVERY, 20,
                "SELECT id FROM orders WHERE status IN ('PENDING','CONFIRMED','PROCESSING','SHIPPING') AND order_type = 'DELIVERY' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE status IN ('PENDING','CONFIRMED','PROCESSING','SHIPPING') AND order_type = 'DELIVERY'", Long.class));
        assertOrderPageMatchesSql(statistics, EMPLOYEE, Role.EMPLOYEE, OrderStatus.COMPLETED, OrderType.DELIVERY, 20,
                "SELECT id FROM orders WHERE status = 'COMPLETED' AND order_type = 'DELIVERY' ORDER BY created_at DESC, id DESC LIMIT 20",
                db.queryForObject("SELECT COUNT(*) FROM orders WHERE status = 'COMPLETED' AND order_type = 'DELIVERY'", Long.class));

        // 4. Verify MySQL 8.4 EXPLAIN plans avoid table scans and avoid filesort on composite index paths.
        String customerPlan = explainTree("SELECT * FROM orders WHERE user_id = 4 ORDER BY created_at DESC, id DESC LIMIT 20");
        assertTrue(customerPlan.contains("ix_orders_user_created"), customerPlan);
        assertFalse(customerPlan.contains("Sort:"), customerPlan);
        assertFalse(customerPlan.contains("Table scan"), customerPlan);

        String customerCountPlan = explainTree("SELECT COUNT(*) FROM orders WHERE user_id = 4");
        assertTrue(customerCountPlan.contains("Covering index lookup"), customerCountPlan);
        assertTrue(customerCountPlan.contains("ix_orders_user_created"), customerCountPlan);

        String customerDeliveryPlan = explainTree("SELECT * FROM orders WHERE user_id = 4 AND order_type = 'DELIVERY' ORDER BY created_at DESC, id DESC LIMIT 20");
        assertTrue(customerDeliveryPlan.contains("ix_orders_user_created"), customerDeliveryPlan);
        assertFalse(customerDeliveryPlan.contains("Sort:"), customerDeliveryPlan);

        for (String status : List.of("PENDING", "COMPLETED")) {
            String statusPlan = explainTree("SELECT * FROM orders WHERE status = '" + status + "' ORDER BY created_at DESC, id DESC LIMIT 20");
            assertTrue(statusPlan.contains("ix_orders_status_created"), status + ": " + statusPlan);
            assertFalse(statusPlan.contains("Sort:"), status + ": " + statusPlan);
            assertFalse(statusPlan.contains("Table scan"), status + ": " + statusPlan);
        }

        String pendingCountPlan = explainTree("SELECT COUNT(*) FROM orders WHERE status = 'PENDING'");
        assertTrue(pendingCountPlan.contains("Covering index lookup"), pendingCountPlan);
        assertTrue(pendingCountPlan.contains("ix_orders_status_created"), pendingCountPlan);

        String queuePlan = explainTree("SELECT * FROM orders WHERE status IN ('PENDING','CONFIRMED','PROCESSING','SHIPPING') ORDER BY created_at DESC, id DESC LIMIT 20");
        assertTrue(queuePlan.contains("ix_orders_status_created"), queuePlan);
        assertFalse(queuePlan.contains("Table scan"), queuePlan);

        String queueCountPlan = explainTree("SELECT COUNT(*) FROM orders WHERE status IN ('PENDING','CONFIRMED','PROCESSING','SHIPPING')");
        assertTrue(queueCountPlan.contains("Covering index range scan"), queueCountPlan);
        assertTrue(queueCountPlan.contains("ix_orders_status_created"), queueCountPlan);

        String completedDeliveryPlan = explainTree("SELECT * FROM orders WHERE status = 'COMPLETED' AND order_type = 'DELIVERY' ORDER BY created_at DESC, id DESC LIMIT 20");
        assertTrue(completedDeliveryPlan.contains("ix_orders_status_created"), completedDeliveryPlan);
        assertFalse(completedDeliveryPlan.contains("Sort:"), completedDeliveryPlan);
    }

    private void assertOrderPageMatchesSql(org.hibernate.stat.Statistics statistics, long actorId, Role role,
            OrderStatus status, OrderType type, int size, String expectedIdsSql, long expectedTotal) {
        long before = statistics.getPrepareStatementCount();
        var page = service.list(actorId, role, status, type, 0, size);
        long statements = statistics.getPrepareStatementCount() - before;
        assertTrue(statements <= 3, "Expected <= 3 SQL statements, got " + statements);
        assertEquals(expectedTotal, page.totalElements());
        assertEquals(db.queryForList(expectedIdsSql, Long.class),
                page.content().stream().map(order -> order.id()).toList());
    }

    private String explainTree(String sql) {
        return db.queryForObject("EXPLAIN FORMAT=TREE " + sql, String.class);
    }

    private CartService cartTarget() {
        return AopTestUtils.getUltimateTargetObject(carts);
    }

    @Test
    void checkoutPersistsSnapshotsUpdatesStockAndClearsCart() {
        int originalStock = stock(1);
        var order = service.create(CUSTOMER, dineIn());
        assertEquals(OrderStatus.PENDING, order.status());
        assertEquals("B05", order.tableNumber());
        assertEquals("Ít cay", order.note());
        assertEquals(List.of(1L, 2L, 14L), order.items().stream().map(item -> item.foodId()).toList());
        int quantity = order.items().stream().filter(item -> item.foodId() == 1).findFirst().orElseThrow().quantity();
        assertEquals(originalStock - quantity, stock(1));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = 1", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM carts WHERE id = 1", Integer.class));
        assertEquals(0, order.totalAmount().compareTo(total(order.id())));
        assertEquals("DINE_IN",
                db.queryForObject("SELECT order_type FROM orders WHERE id = ?", String.class, order.id()));
        db.update("UPDATE foods SET name = 'Tên mới sau checkout', price = price + 1000 WHERE id = 1");
        var read = service.get(CUSTOMER, Role.CUSTOMER, order.id());
        assertEquals(order.items(), read.items());
        assertEquals(order.totalAmount(), read.totalAmount());
        assertEquals(order.createdAt(), read.createdAt());
    }

    @Test void twoCustomersCompetingForLastServingCreateOnlyOneOrder() throws Exception {
        db.update("DELETE FROM cart_items");
        db.update("INSERT INTO cart_items (cart_id, food_id, quantity) VALUES (1, 1, 1), (2, 1, 1)");
        db.update("UPDATE foods SET stock_quantity = 1 WHERE id = 1");

        var outcomes = race(() -> checkoutOutcome(4), () -> checkoutOutcome(5));

        assertEquals(List.of("CREATED", "INSUFFICIENT_STOCK"), outcomes.stream().sorted().toList());
        assertEquals(0, stock(1));
        assertEquals(9, db.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
        long winner = db.queryForObject("SELECT user_id FROM orders ORDER BY id DESC LIMIT 1", Long.class);
        assertTrue(carts.getCart(winner).items().isEmpty());
        assertEquals(1, carts.getCart(winner == 4 ? 5 : 4).items().getFirst().quantity());
    }

    @Test void concurrentCheckoutOfSameCartConsumesItOnce() throws Exception {
        int before = stock(1);
        var outcomes = race(() -> checkoutOutcome(CUSTOMER), () -> checkoutOutcome(CUSTOMER));

        assertEquals(List.of("CREATED", "EMPTY_CART"), outcomes.stream().sorted().toList());
        assertEquals(9, db.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
        assertEquals(before - 2, stock(1));
        assertTrue(carts.getCart(CUSTOMER).items().isEmpty());
    }

    @Test void additionDuringCheckoutIsEitherOrderedOrStillInCart() throws Exception {
        int before = stock(5);
        var outcomes = race(() -> checkoutOutcome(CUSTOMER), () -> {
            carts.addToCart(CUSTOMER, add(5, 1));
            return "ADDED";
        });

        assertEquals(List.of("CREATED", "ADDED"), outcomes);
        int ordered = db.queryForObject("""
                SELECT COALESCE(SUM(quantity), 0) FROM order_items
                WHERE order_id = (SELECT MAX(id) FROM orders) AND food_id = 5""", Integer.class);
        int remaining = carts.getCart(CUSTOMER).items().stream()
                .filter(item -> item.food().id() == 5).mapToInt(item -> item.quantity()).sum();
        assertEquals(1, ordered + remaining);
        assertEquals(before - ordered, stock(5));
    }

    private String checkoutOutcome(long customer) {
        try {
            service.create(customer, dineIn());
            return "CREATED";
        } catch (BusinessException error) {
            return error.code();
        }
    }

    @Test
    void timestampsAreStoredAsUtcWallClock(@Autowired JdbcTemplate applicationJdbc) {
        assertEquals("+00:00", applicationJdbc.queryForObject("SELECT @@session.time_zone", String.class));
        var order = service.create(CUSTOMER, dineIn());
        var stored = db.queryForObject("SELECT created_at FROM orders WHERE id = ?", LocalDateTime.class, order.id());
        assertEquals(order.createdAt(), stored.toInstant(ZoneOffset.UTC));
        assertTrue(Duration.between(stored.toInstant(ZoneOffset.UTC), Instant.now()).abs().toMinutes() < 2,
                "created_at phải là giờ UTC hiện tại, không lệch theo múi giờ JVM");
        var confirmed = service.confirm(EMPLOYEE, order.id());
        var confirmedAt = db.queryForObject("SELECT confirmed_at FROM orders WHERE id = ?", LocalDateTime.class,
                order.id());
        assertEquals(confirmed.confirmedAt(), confirmedAt.toInstant(ZoneOffset.UTC));
    }

    @Test
    void batchReservationUsesOneLockedReadAndCommitsEveryStockUpdate(@Autowired EntityManagerFactory factory) {
        int first = stock(1);
        int second = stock(2);
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        var snapshots = foodService.reserveStock(java.util.Map.of(1L, 1, 2L, 1));
        assertEquals(3, statistics.getPrepareStatementCount(), "One locked SELECT and two UPDATEs");
        assertEquals(first - 1, snapshots.get(1L).stockQuantity());
        assertEquals(first - 1, stock(1));
        assertEquals(second - 1, stock(2));
    }

    @Test
    void checkoutsWithOppositeCartItemOrderReserveStockWithoutDeadlock() throws Exception {
        db.update("DELETE FROM cart_items WHERE cart_id IN (1, 2)");
        db.update("INSERT INTO cart_items (cart_id, food_id, quantity) VALUES (1, 2, 1), (1, 1, 1), (2, 1, 1), (2, 2, 1)");
        int first = stock(1);
        int second = stock(2);
        var outcomes = race(() -> checkoutOutcome(4), () -> checkoutOutcome(5));
        assertEquals(List.of("CREATED", "CREATED"), outcomes);
        assertEquals(first - 2, stock(1));
        assertEquals(second - 2, stock(2));
        assertTrue(carts.getCart(4L).items().isEmpty());
        assertTrue(carts.getCart(5L).items().isEmpty());
    }

    @Test
    void cartClearFailureRollsBackHeaderItemsStockAndCart() {
        int originalStock = stock(1);
        int originalCartItems = db.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = 1", Integer.class);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("Synthetic cart failure");
        }).when(cartTarget()).clearCart(anyLong());
        assertThrows(IllegalStateException.class, () -> service.create(CUSTOMER, dineIn()));
        assertEquals(8, db.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
        assertEquals(16, db.queryForObject("SELECT COUNT(*) FROM order_items", Integer.class));
        assertEquals(originalStock, stock(1));
        assertEquals(originalCartItems,
                db.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = 1", Integer.class));
    }

    @Test
    void unavailableOrMissingFoodRollsBackEarlierReservations() {
        int stock1 = stock(1);
        db.update("UPDATE foods SET status = 'INACTIVE' WHERE id = 14");
        assertCode("FOOD_UNAVAILABLE", () -> service.create(CUSTOMER, dineIn()));
        assertEquals(stock1, stock(1));
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = 1", Integer.class));
        db.update("UPDATE foods SET status = 'ACTIVE', stock_quantity = 1 WHERE id = 14");
        assertCode("INSUFFICIENT_STOCK", () -> service.create(CUSTOMER, dineIn()));
        assertEquals(stock1, stock(1));
        assertEquals(1, stock(14));
        assertEquals(8, db.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
    }

    @Test
    void customerScopeEmployeeFiltersAndBothServingFlowsUseRealMysql() {
        var own = service.list(CUSTOMER, Role.CUSTOMER, null, null, 0, 20);
        assertTrue(own.content().stream().allMatch(order -> order.userId() == 4));
        assertEquals(db.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = 4", Long.class),
                own.totalElements());
        assertEquals(own.totalElements(), own.content().size());
        var newestFirst = own.content().stream().map(order -> order.createdAt()).toList();
        assertEquals(newestFirst.stream().sorted(java.util.Comparator.reverseOrder()).toList(), newestFirst);
        var active = service.list(EMPLOYEE, Role.EMPLOYEE, null, null, 0, 20);
        assertEquals(5, active.totalElements());
        assertTrue(active.content().stream().noneMatch(
                order -> order.status() == OrderStatus.COMPLETED || order.status() == OrderStatus.CANCELLED));
        assertTrue(service.list(EMPLOYEE, Role.EMPLOYEE, OrderStatus.SHIPPING, OrderType.DINE_IN, 0, 20).content()
                .isEmpty());
        assertTrue(service.list(EMPLOYEE, Role.EMPLOYEE, null, OrderType.DELIVERY, 0, 20).content().stream()
                .allMatch(order -> order.orderType() == OrderType.DELIVERY));
        var page = service.list(CUSTOMER, Role.CUSTOMER, null, null, 0, 1);
        assertEquals(1, page.content().size());
        assertEquals(own.totalElements(), page.totalElements());
        var second = service.list(CUSTOMER, Role.CUSTOMER, null, null, 1, 1);
        assertEquals(own.content().get(1).id(), second.content().getFirst().id());
        assertTrue(service.list(CUSTOMER, Role.CUSTOMER, null, null, 1000, 20).content().isEmpty());
        assertEquals(OrderStatus.PROCESSING, service.updateStatus(EMPLOYEE, 1002, OrderStatus.PROCESSING).status());
        assertCode("INVALID_ORDER_TRANSITION", () -> service.updateStatus(EMPLOYEE, 1002, OrderStatus.SHIPPING));
        assertEquals(OrderStatus.COMPLETED, service.updateStatus(EMPLOYEE, 1002, OrderStatus.COMPLETED).status());
        var confirmed = service.confirm(EMPLOYEE, 1008);
        assertEquals(2L, confirmed.confirmedBy());
        assertNotNull(confirmed.confirmedAt());
        service.updateStatus(EMPLOYEE, 1008, OrderStatus.PROCESSING);
        service.updateStatus(EMPLOYEE, 1008, OrderStatus.SHIPPING);
        assertNotNull(service.updateStatus(EMPLOYEE, 1008, OrderStatus.COMPLETED).completedAt());
        assertEquals("COMPLETED", db.queryForObject("SELECT status FROM orders WHERE id = 1008", String.class));
        assertEquals(2L, db.queryForObject("SELECT confirmed_by FROM orders WHERE id = 1008", Long.class));
    }

    @Test
    void employeeCancellationKeepsConfirmationAndRollsBackIfSavingFails() {
        int originalStock = stock(13);
        var cancelled = service.updateStatus(EMPLOYEE, 1003, OrderStatus.CANCELLED);
        assertEquals(OrderStatus.CANCELLED, cancelled.status());
        assertNotNull(cancelled.confirmedBy());
        assertNotNull(cancelled.confirmedAt());
        assertNotNull(cancelled.cancelledAt());
        assertEquals(originalStock + 2, stock(13));
        int before = stock(1);
        assertThrows(RuntimeException.class, () -> transactions.executeWithoutResult(status -> {
            service.cancel(CUSTOMER, 1001);
            throw new IllegalStateException("Synthetic failure after save");
        }));
        assertEquals(before, stock(1));
        assertEquals(OrderStatus.PENDING, service.get(CUSTOMER, Role.CUSTOMER, 1001).status());
    }

    @Test
    void cancellationRestoresStockOfFoodThatStoppedSelling() {
        int originalStock = stock(1);
        db.update("UPDATE foods SET status = 'INACTIVE' WHERE id = 1");
        service.cancel(CUSTOMER, 1001);
        assertEquals(originalStock + 2, stock(1));
        assertEquals("CANCELLED", db.queryForObject("SELECT status FROM orders WHERE id = 1001", String.class));
    }

    @Test
    void missingOrEmptyCartsDoNotCreateOrders() {
        db.update("DELETE FROM carts WHERE user_id = 6");
        assertCode("EMPTY_CART", () -> service.create(6, dineIn()));
        assertEquals(0, cartRows(6));
        db.update("DELETE FROM cart_items WHERE cart_id = 1");
        assertCode("EMPTY_CART", () -> service.create(CUSTOMER, dineIn()));
        assertEquals(8, db.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
    }

    @Test
    void userWithoutCartSeesEmptyCartAndReadsDoNotInsertRows() {
        db.update("DELETE FROM carts WHERE user_id = 6");
        var cart = carts.getCart(6L);
        assertNull(cart.id());
        assertEquals(6L, cart.userId());
        assertTrue(cart.items().isEmpty());
        assertEquals(0, cartRows(6));
        assertEquals("CART_ITEM_NOT_FOUND", assertThrows(BusinessException.class,
                () -> carts.updateCartItem(6L, 1L, new UpdateCartItemRequest(2))).code());
        assertEquals("CART_ITEM_NOT_FOUND", assertThrows(BusinessException.class,
                () -> carts.removeCartItem(6L, 1L)).code());
        assertEquals(0, cartRows(6));
        assertEquals(2, db.queryForObject("SELECT quantity FROM cart_items WHERE id = 1", Integer.class));
        carts.addToCart(6L, add(5, 1));
        assertEquals(1, cartRows(6));
    }

    @Test
    void cartCrudFeedsDeliveryCheckoutAndProtectsOtherOwners() {
        var cart = carts.addToCart(4L, add(5, 2));
        var tea = cart.items().stream().filter(item -> item.food().id() == 5).findFirst().orElseThrow();
        assertNotNull(tea.id());
        assertEquals("ACTIVE", tea.food().status());
        var update = new UpdateCartItemRequest(3);
        carts.updateCartItem(4L, tea.id(), update);
        assertEquals("CART_ITEM_NOT_FOUND", assertThrows(BusinessException.class,
                () -> carts.removeCartItem(5L, tea.id())).code());
        assertEquals("CART_ITEM_NOT_FOUND", assertThrows(BusinessException.class,
                () -> carts.updateCartItem(5L, tea.id(), update)).code());
        carts.removeCartItem(4L, 2L);
        int before = stock(5);
        var order = service.create(CUSTOMER, new CreateOrderRequest(
                OrderType.DELIVERY, null, "Khách", "0900000004", "Địa chỉ", PaymentMethod.COD, null));
        assertEquals(3, order.items().stream().filter(item -> item.foodId() == 5).findFirst().orElseThrow().quantity());
        assertFalse(order.items().stream().anyMatch(item -> item.foodId() == 2));
        assertEquals(before - 3, stock(5));
        assertTrue(carts.getCart(4L).items().isEmpty());
        assertEquals(3, carts.getCart(5L).items().size());
    }

    @Test
    void cartProjectionPreservesEveryFoodFieldAndEmptyCartId(@Autowired EntityManagerFactory factory) {
        db.update("UPDATE foods SET status = 'INACTIVE', image_url = 'https://example.test/pho.png' WHERE id = 2");
        var expected = foodService.findByIds(List.of(1L, 2L, 14L));
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        var cart = carts.getCart(4L);
        assertEquals(1L, cart.id());
        assertEquals(4L, cart.userId());
        assertEquals(List.of(1L, 2L, 3L), cart.items().stream().map(item -> item.id()).toList());
        assertEquals(List.of(2, 1, 2), cart.items().stream().map(item -> item.quantity()).toList());
        cart.items().forEach(item -> assertEquals(expected.get(item.food().id()), item.food()));
        assertEquals(1, statistics.getPrepareStatementCount());
        assertEquals(0, statistics.getEntityLoadCount());
        assertEquals(0, statistics.getCollectionLoadCount());

        db.update("DELETE FROM cart_items WHERE cart_id = 1");
        statistics.clear();
        var empty = carts.getCart(4L);
        assertEquals(1L, empty.id());
        assertTrue(empty.items().isEmpty());
        assertEquals(1, statistics.getPrepareStatementCount());
        db.update("DELETE FROM carts WHERE user_id = 6");
        statistics.clear();
        assertNull(carts.getCart(6L).id());
        assertEquals(1, statistics.getPrepareStatementCount());
        assertEquals(0, statistics.getEntityLoadCount());
    }

    @Test
    void cartReadCostStaysBoundedForOneTenAndFiftyItems(@Autowired EntityManagerFactory factory) {
        db.update("""
                INSERT INTO foods (id, category_id, name, price, stock_quantity, status)
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 50)
                SELECT 100 + i, 1, CONCAT('Cart food ', i), 12345.67, 100, 'ACTIVE' FROM n
                """);
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        for (int size : List.of(1, 10, 50)) {
            db.update("DELETE FROM cart_items WHERE cart_id = 1");
            db.update("""
                    INSERT INTO cart_items (cart_id, food_id, quantity)
                    SELECT 1, id, id - 100 FROM foods WHERE id > 100 AND id <= ? ORDER BY id DESC
                    """, 100 + size);
            statistics.clear();
            var cart = carts.getCart(4L);
            assertEquals(size, cart.items().size());
            assertEquals(1, statistics.getPrepareStatementCount(), "SQL count for " + size + " items");
            assertEquals(0, statistics.getEntityLoadCount());
            assertEquals(cart.items().stream().map(item -> item.id()).sorted().toList(),
                    cart.items().stream().map(item -> item.id()).toList());
            cart.items().forEach(item -> {
                assertEquals(item.food().id() - 100, item.quantity().longValue());
                assertEquals(new BigDecimal("12345.67"), item.food().price());
                assertNull(item.food().description());
                assertNull(item.food().imageUrl());
            });
        }
    }

    @Test
    void cartWritesReturnPersistedResponsesWithoutAggregateMerges(@Autowired EntityManagerFactory factory) {
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        var added = carts.addToCart(4L, add(5, 2));
        assertEquals(1, statistics.getFlushCount());
        assertEquals(added, carts.getCart(4L));
        statistics.clear();
        var incremented = carts.addToCart(4L, add(5, 1));
        assertEquals(1, statistics.getFlushCount());
        assertEquals(incremented, carts.getCart(4L));
        long itemId = incremented.items().stream().filter(item -> item.food().id() == 5)
                .findFirst().orElseThrow().id();
        statistics.clear();
        var updated = carts.updateCartItem(4L, itemId, new UpdateCartItemRequest(7));
        assertEquals(3, statistics.getPrepareStatementCount());
        assertEquals(0, statistics.getEntityLoadCount(), "The owner lock and cart response are scalar projections");
        assertEquals(updated, carts.getCart(4L));
        statistics.clear();
        var removed = carts.removeCartItem(4L, itemId);
        assertEquals(1, statistics.getFlushCount());
        assertEquals(removed, carts.getCart(4L));
        statistics.clear();
        carts.clearCart(4L);
        assertEquals(4, statistics.getPrepareStatementCount(), "Owner/cart/items reads and one bulk DELETE");
        assertTrue(carts.getCart(4L).items().isEmpty());
    }

    @Test
    void bulkClearKeepsOtherManagedChangesAndAllowsAnotherAddInTheSameTransaction(
            @Autowired jakarta.persistence.EntityManager em) {
        transactions.executeWithoutResult(status -> {
            var heldCart = em.find(org.example.entity.Cart.class, 1L);
            var heldItem = em.find(org.example.entity.CartItem.class, 1L);
            var user = em.find(org.example.entity.User.class, 5L);
            user.setFullName("Pending before clear");
            carts.clearCart(4L);
            assertTrue(heldCart.getItems().isEmpty());
            heldItem.setQuantity(99); // Deleted children must not flush stale updates later.
            var added = carts.addToCart(4L, add(1, 1));
            assertEquals(1, added.items().size());
            assertEquals(1, added.items().getFirst().quantity());
            user.setFullName("Pending after clear");
        });
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = 1", Integer.class));
        assertEquals(1, db.queryForObject("SELECT quantity FROM cart_items WHERE cart_id = 1", Integer.class));
        assertEquals("Pending after clear", db.queryForObject("SELECT full_name FROM users WHERE id = 5", String.class));
    }

    @Test
    void bulkClearRollsBackAndKeepsTheExistingCartId() {
        var original = carts.getCart(4L);
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            carts.clearCart(4L);
            var empty = carts.getCart(4L);
            assertEquals(original.id(), empty.id());
            assertTrue(empty.items().isEmpty());
            throw new IllegalStateException("rollback bulk clear");
        }));
        assertEquals(original, carts.getCart(4L));
    }

    @Test
    void quantityUpdateKeepsLoadedItemsAndOtherPendingEntitiesConsistent(
            @Autowired jakarta.persistence.EntityManager em) {
        transactions.executeWithoutResult(status -> {
            var loaded = em.find(org.example.entity.CartItem.class, 1L);
            var user = em.find(org.example.entity.User.class, 5L);
            user.setFullName("Pending change before cart update");
            var result = carts.updateCartItem(4L, 1L, new UpdateCartItemRequest(7));
            assertEquals(7, loaded.getQuantity());
            assertEquals(7, result.items().stream().filter(i -> i.id() == 1L).findFirst().orElseThrow().quantity());
            carts.addToCart(4L, add(1, 1));
            assertEquals(8, loaded.getQuantity());
            user.setFullName("Pending change after cart update");
        });
        assertEquals(8, db.queryForObject("SELECT quantity FROM cart_items WHERE id = 1", Integer.class));
        assertEquals("Pending change after cart update",
                db.queryForObject("SELECT full_name FROM users WHERE id = 5", String.class));
    }

    @Test
    void settingTheExistingQuantityStillReturnsTheCartAndMissingItemRemains404() {
        var original = carts.getCart(4L);
        int quantity = original.items().stream().filter(i -> i.id() == 1L).findFirst().orElseThrow().quantity();
        assertEquals(original, carts.updateCartItem(4L, 1L, new UpdateCartItemRequest(quantity)));
        assertEquals("CART_ITEM_NOT_FOUND", assertThrows(BusinessException.class,
                () -> carts.updateCartItem(4L, Long.MAX_VALUE, new UpdateCartItemRequest(3))).code());
        assertEquals("CART_ITEM_NOT_FOUND", assertThrows(BusinessException.class,
                () -> carts.updateCartItem(5L, 1L, new UpdateCartItemRequest(3))).code());
        assertEquals(original, carts.getCart(4L));
    }

    @Test
    void allCartWritesRollBackIncludingFirstCartAndGeneratedItemIds() {
        var original = carts.getCart(4L);
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            carts.addToCart(4L, add(5, 2));
            carts.addToCart(4L, add(1, 1));
            carts.updateCartItem(4L, 2L, new UpdateCartItemRequest(7));
            carts.removeCartItem(4L, 3L);
            throw new IllegalStateException("rollback cart writes");
        }));
        assertEquals(original, carts.getCart(4L));
        db.update("DELETE FROM carts WHERE user_id = 6");
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            var created = carts.addToCart(6L, add(5, 2));
            assertNotNull(created.id());
            assertNotNull(created.items().getFirst().id());
            throw new IllegalStateException("rollback first cart");
        }));
        assertEquals(0, cartRows(6));
    }

    @Test
    void removingLastItemReturnsExistingEmptyCartAndRollsBack() {
        var added = carts.addToCart(6L, add(5, 1));
        long itemId = added.items().getFirst().id();
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            var removed = carts.removeCartItem(6L, itemId);
            assertEquals(added.id(), removed.id());
            assertTrue(removed.items().isEmpty());
            throw new IllegalStateException("rollback last removal");
        }));
        assertEquals(added, carts.getCart(6L));
        var removed = carts.removeCartItem(6L, itemId);
        assertEquals(added.id(), removed.id());
        assertTrue(removed.items().isEmpty());
        assertEquals(removed, carts.getCart(6L));
    }

    @Test
    void concurrentFirstAddsAndIncrementsDoNotLoseQuantities() throws Exception {
        db.update("DELETE FROM carts WHERE user_id = 6");
        Callable<Boolean> add = () -> {
            carts.addToCart(6L, add(5, 1));
            return true;
        };
        assertEquals(List.of(true, true), race(add, add));
        assertEquals(1, cartRows(6));
        assertEquals(2, carts.getCart(6L).items().getFirst().quantity());
        assertEquals(List.of(true, true), race(add, add));
        assertEquals(1, carts.getCart(6L).items().size());
        assertEquals(4, carts.getCart(6L).items().getFirst().quantity());
    }

    @Test
    void removalDuringCheckoutIsEitherOrderedOrRemoved() throws Exception {
        int before = stock(1);
        var outcomes = race(() -> checkoutOutcome(4), () -> {
            try {
                carts.removeCartItem(4L, 1L);
                return "REMOVED";
            } catch (BusinessException error) {
                return error.code();
            }
        });
        assertEquals("CREATED", outcomes.getFirst());
        int ordered = db.queryForObject("""
                SELECT COALESCE(SUM(quantity), 0) FROM order_items
                WHERE order_id = (SELECT MAX(id) FROM orders) AND food_id = 1""", Integer.class);
        assertEquals(outcomes.get(1).equals("REMOVED") ? 0 : 2, ordered);
        assertTrue(List.of("REMOVED", "CART_ITEM_NOT_FOUND").contains(outcomes.get(1)));
        assertEquals(before - ordered, stock(1));
        assertTrue(carts.getCart(4L).items().isEmpty());
    }

    @Test
    void quantityUpdateDuringCheckoutIsEitherOrderedOrRejected() throws Exception {
        int before = stock(1);
        var outcomes = race(() -> checkoutOutcome(4), () -> {
            try {
                carts.updateCartItem(4L, 1L, new UpdateCartItemRequest(7));
                return "UPDATED";
            } catch (BusinessException error) {
                return error.code();
            }
        });
        assertEquals("CREATED", outcomes.getFirst());
        assertTrue(List.of("UPDATED", "CART_ITEM_NOT_FOUND").contains(outcomes.get(1)));
        int ordered = db.queryForObject("""
                SELECT quantity FROM order_items
                WHERE order_id = (SELECT MAX(id) FROM orders) AND food_id = 1""", Integer.class);
        assertEquals(outcomes.get(1).equals("UPDATED") ? 7 : 2, ordered);
        assertEquals(before - ordered, stock(1));
        assertTrue(carts.getCart(4L).items().isEmpty());
    }

    @Test
    void cartShowsFoodThatStoppedSellingButCannotAddIt() {
        db.update("UPDATE foods SET status = 'INACTIVE' WHERE id = 2");
        var item = carts.getCart(4L).items().stream().filter(i -> i.food().id() == 2).findFirst().orElseThrow();
        assertEquals("INACTIVE", item.food().status());
        assertEquals("FOOD_UNAVAILABLE",
                assertThrows(BusinessException.class, () -> carts.addToCart(4L, add(2, 1))).code());
        assertEquals("FOOD_NOT_FOUND",
                assertThrows(BusinessException.class, () -> carts.addToCart(4L, add(999, 1))).code());
        assertEquals(1,
                db.queryForObject("SELECT quantity FROM cart_items WHERE cart_id = 1 AND food_id = 2", Integer.class));
    }

    @Test
    void cartTimestampsComeFromMysql() {
        db.update("DELETE FROM carts WHERE user_id = 6");
        carts.addToCart(6L, add(5, 1));
        var item = carts.getCart(6L).items().getFirst();
        var update = new UpdateCartItemRequest(4);
        carts.updateCartItem(6L, item.id(), update);
        carts.addToCart(6L, add(1, 1));
        carts.removeCartItem(6L, item.id());
        assertEquals(Boolean.TRUE, db.queryForObject("""
                SELECT updated_at >= created_at AND TIMESTAMPDIFF(SECOND, updated_at, NOW(6)) < 60
                FROM carts WHERE user_id = 6""", Boolean.class));
        assertEquals(Boolean.TRUE, db.queryForObject("""
                SELECT ci.updated_at >= ci.created_at AND TIMESTAMPDIFF(SECOND, ci.created_at, NOW(6)) < 60
                FROM cart_items ci JOIN carts c ON c.id = ci.cart_id WHERE c.user_id = 6""", Boolean.class));
    }

    @Test
    void quantityOverflowDoesNotChangeCart() {
        db.update("UPDATE cart_items SET quantity = ? WHERE id = 1", Integer.MAX_VALUE);
        var error = assertThrows(BusinessException.class, () -> carts.addToCart(4L, add(1, 1)));
        assertEquals(BusinessException.Type.INVALID, error.type());
        assertEquals(Integer.MAX_VALUE,
                db.queryForObject("SELECT quantity FROM cart_items WHERE id = 1", Integer.class));
    }

    @Test
    void concurrentCancellationRestoresStockExactlyOnce() throws Exception {
        int original1 = stock(1);
        int original5 = stock(5);
        Callable<Boolean> cancel = () -> {
            try {
                service.cancel(CUSTOMER, 1001);
                return true;
            } catch (BusinessException error) {
                assertEquals("INVALID_ORDER_TRANSITION", error.code());
                return false;
            }
        };
        assertExactlyOneSucceeds(race(cancel, cancel));
        assertEquals(original1 + 2, stock(1));
        assertEquals(original5 + 2, stock(5));
        assertEquals("CANCELLED", orderStatus(1001));
    }

    @Test
    void concurrentCustomerCancelAndEmployeeConfirmSerializeCleanly() throws Exception {
        int original1 = stock(1);
        int original5 = stock(5);
        Callable<Boolean> cancel = () -> {
            try {
                service.cancel(CUSTOMER, 1001);
                return true;
            } catch (BusinessException error) {
                assertEquals("INVALID_ORDER_TRANSITION", error.code());
                return false;
            }
        };
        Callable<Boolean> confirm = () -> {
            try {
                service.confirm(EMPLOYEE, 1001);
                return true;
            } catch (BusinessException error) {
                assertEquals("INVALID_ORDER_TRANSITION", error.code());
                return false;
            }
        };
        List<Boolean> results = race(cancel, confirm);
        assertExactlyOneSucceeds(results);
        if (results.get(0)) {
            assertEquals("CANCELLED", orderStatus(1001));
            assertNull(db.queryForObject("SELECT confirmed_by FROM orders WHERE id = 1001", Long.class));
            assertNotNull(db.queryForObject("SELECT cancelled_at FROM orders WHERE id = 1001", LocalDateTime.class));
            assertEquals(original1 + 2, stock(1));
            assertEquals(original5 + 2, stock(5));
        } else {
            assertEquals("CONFIRMED", orderStatus(1001));
            assertEquals(EMPLOYEE, db.queryForObject("SELECT confirmed_by FROM orders WHERE id = 1001", Long.class));
            assertNotNull(db.queryForObject("SELECT confirmed_at FROM orders WHERE id = 1001", LocalDateTime.class));
            assertNull(db.queryForObject("SELECT cancelled_at FROM orders WHERE id = 1001", LocalDateTime.class));
            assertEquals(original1, stock(1));
            assertEquals(original5, stock(5));
        }
    }

    @Test
    void concurrentEmployeeStatusUpdatesNeverOverwriteEachOther() throws Exception {
        int original13 = stock(13);
        int original17 = stock(17);
        Callable<Boolean> moveToCompleted = () -> {
            try {
                service.updateStatus(2L, 1003, OrderStatus.COMPLETED);
                return true;
            } catch (BusinessException error) {
                assertEquals("INVALID_ORDER_TRANSITION", error.code());
                return false;
            }
        };
        Callable<Boolean> moveToCancelled = () -> {
            try {
                service.updateStatus(3L, 1003, OrderStatus.CANCELLED);
                return true;
            } catch (BusinessException error) {
                assertEquals("INVALID_ORDER_TRANSITION", error.code());
                return false;
            }
        };
        List<Boolean> results = race(moveToCompleted, moveToCancelled);
        assertExactlyOneSucceeds(results);
        if (results.get(0)) {
            assertEquals("COMPLETED", orderStatus(1003));
            assertNotNull(db.queryForObject("SELECT completed_at FROM orders WHERE id = 1003", LocalDateTime.class));
            assertNull(db.queryForObject("SELECT cancelled_at FROM orders WHERE id = 1003", LocalDateTime.class));
            assertEquals(original13, stock(13));
            assertEquals(original17, stock(17));
        } else {
            assertEquals("CANCELLED", orderStatus(1003));
            assertNotNull(db.queryForObject("SELECT cancelled_at FROM orders WHERE id = 1003", LocalDateTime.class));
            assertNull(db.queryForObject("SELECT completed_at FROM orders WHERE id = 1003", LocalDateTime.class));
            assertEquals(original13 + 2, stock(13));
            assertEquals(original17 + 2, stock(17));
        }
    }

    @Test
    void concurrentEmployeeConfirmRecordsSingleConfirmer() throws Exception {
        int original1 = stock(1);
        int original5 = stock(5);
        Callable<Boolean> confirmByEmployee2 = () -> {
            try {
                service.confirm(2L, 1001);
                return true;
            } catch (BusinessException error) {
                assertEquals("INVALID_ORDER_TRANSITION", error.code());
                return false;
            }
        };
        Callable<Boolean> confirmByEmployee3 = () -> {
            try {
                service.confirm(3L, 1001);
                return true;
            } catch (BusinessException error) {
                assertEquals("INVALID_ORDER_TRANSITION", error.code());
                return false;
            }
        };
        List<Boolean> results = race(confirmByEmployee2, confirmByEmployee3);
        assertExactlyOneSucceeds(results);
        long expectedConfirmer = results.get(0) ? 2L : 3L;
        assertEquals("CONFIRMED", orderStatus(1001));
        assertEquals(expectedConfirmer,
                db.queryForObject("SELECT confirmed_by FROM orders WHERE id = 1001", Long.class));
        assertNotNull(db.queryForObject("SELECT confirmed_at FROM orders WHERE id = 1001", LocalDateTime.class));
        assertEquals(original1, stock(1));
        assertEquals(original5, stock(5));
    }

    @Test
    void secondStatusChangeWaitsForOrderLockAndReadsCommittedState() throws Exception {
        int original1 = stock(1);
        int original5 = stock(5);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var locker = pool.submit(() -> transactions.executeWithoutResult(status -> {
                Order lockedOrder = orderRepository.lockById(1001L).orElseThrow();
                locked.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
                Instant now = Instant.now();
                lockedOrder.setStatus(OrderStatus.CONFIRMED);
                lockedOrder.setConfirmedBy(EMPLOYEE);
                lockedOrder.setConfirmedAt(now);
                lockedOrder.setUpdatedAt(now);
            }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                var cancelFuture = pool.submit(() -> {
                    started.countDown();
                    try {
                        return service.cancel(CUSTOMER, 1001);
                    } finally {
                        finished.countDown();
                    }
                });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertFalse(finished.await(250, TimeUnit.MILLISECONDS));
                release.countDown();
                locker.get(15, TimeUnit.SECONDS);
                var thrown = assertThrows(ExecutionException.class, () -> cancelFuture.get(15, TimeUnit.SECONDS));
                var business = assertInstanceOf(BusinessException.class, thrown.getCause());
                assertEquals("INVALID_ORDER_TRANSITION", business.code());
                assertEquals("CONFIRMED", orderStatus(1001));
                assertEquals(original1, stock(1));
                assertEquals(original5, stock(5));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void concurrentCancellationsWithOppositeItemOrderDoNotDeadlock() throws Exception {
        db.update("DELETE FROM order_items WHERE order_id = 1008");
        db.update(
                "INSERT INTO order_items (order_id, food_id, food_name, unit_price, quantity) VALUES (1008, 5, 'Trà đào', 25000.00, 3)");
        db.update(
                "INSERT INTO order_items (order_id, food_id, food_name, unit_price, quantity) VALUES (1008, 1, 'Phở bò tái', 65000.00, 4)");
        int original1 = stock(1);
        int original5 = stock(5);

        List<OrderStatus> results = race(
                () -> service.updateStatus(EMPLOYEE, 1001, OrderStatus.CANCELLED).status(),
                () -> service.updateStatus(EMPLOYEE, 1008, OrderStatus.CANCELLED).status());

        assertEquals(List.of(OrderStatus.CANCELLED, OrderStatus.CANCELLED), results);
        assertEquals("CANCELLED", orderStatus(1001));
        assertEquals("CANCELLED", orderStatus(1008));
        assertEquals(original1 + 6, stock(1));
        assertEquals(original5 + 5, stock(5));
    }

    @Test
    void concurrentCancelAndAdminFoodUpdatePreserveRestoredStock() throws Exception {
        int original1 = stock(1);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var cancelTx = pool.submit(() -> transactions.executeWithoutResult(status -> {
                service.cancel(CUSTOMER, 1001);
                locked.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
            }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                var deleteFuture = pool.submit(() -> {
                    started.countDown();
                    try {
                        foodService.deleteFood(1L);
                    } finally {
                        finished.countDown();
                    }
                });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertFalse(finished.await(250, TimeUnit.MILLISECONDS));
                release.countDown();
                cancelTx.get(15, TimeUnit.SECONDS);
                deleteFuture.get(15, TimeUnit.SECONDS);
                assertEquals("INACTIVE", db.queryForObject("SELECT status FROM foods WHERE id = 1", String.class));
                assertEquals(original1 + 2, stock(1));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void releaseStockOverflowRollsBackEntireCancellation() {
        int original1 = stock(1);
        db.update("UPDATE foods SET stock_quantity = ? WHERE id = 5", Integer.MAX_VALUE);
        assertCode("STOCK_OVERFLOW", () -> service.cancel(CUSTOMER, 1001));
        assertEquals("PENDING", orderStatus(1001));
        assertNull(db.queryForObject("SELECT cancelled_at FROM orders WHERE id = 1001", LocalDateTime.class));
        assertEquals(original1, stock(1));
        assertEquals(Integer.MAX_VALUE, stock(5));
    }

    @Test
    void cartWriteAndCheckoutRollBackTogether() {
        int before = stock(5);
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            carts.addToCart(4L, add(5, 2));
            service.create(CUSTOMER, dineIn());
            throw new IllegalStateException("rollback cart and checkout");
        }));
        assertEquals(before, stock(5));
        assertEquals(3, carts.getCart(4L).items().size());
        assertEquals(8, db.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
    }

    private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var a = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return first.call();
            });
            var b = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return second.call();
            });
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
    }

    private static void assertExactlyOneSucceeds(List<Boolean> results) {
        assertEquals(1, results.stream().filter(ok -> ok).count(), "đúng một trong hai tác vụ thành công");
    }

    private String orderStatus(long orderId) {
        return db.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
    }

    private static AddToCartRequest add(long foodId, int quantity) {
        return new AddToCartRequest(foodId, quantity);
    }

    private int stock(long id) {
        return db.queryForObject("SELECT stock_quantity FROM foods WHERE id = ?", Integer.class, id);
    }

    private int cartRows(long userId) {
        return db.queryForObject("SELECT COUNT(*) FROM carts WHERE user_id = ?", Integer.class, userId);
    }

    private BigDecimal total(long orderId) {
        return db.queryForObject("SELECT COALESCE(SUM(unit_price * quantity), 0) FROM order_items WHERE order_id = ?",
                BigDecimal.class, orderId);
    }
}
