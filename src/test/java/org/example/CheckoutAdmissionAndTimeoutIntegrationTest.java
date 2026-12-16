package org.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.MeterRegistry;
import org.example.platform.checkout.CheckoutAdmissionGate;
import org.example.service.TokenIssuer;
import org.example.shared.api.AuthenticatedUser;
import org.example.shared.api.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class CheckoutAdmissionAndTimeoutIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("checkout_admission");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static DriverManagerDataSource adminDs;
    private static JdbcTemplate db;
    private ConfigurableApplicationContext app;

    @BeforeAll
    static void initDatabase() {
        adminDs = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        db = new JdbcTemplate(adminDs);
    }

    @BeforeEach
    void resetDatabase() {
        // Re-seed base rows cleanly when schema already exists; first test creates tables via Flyway if needed.
        Integer tables = db.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'foods'",
                Integer.class);
        if (tables != null && tables == 1) {
            seedFreshData();
        }
    }

    @AfterEach
    void closeContext() {
        if (app != null) {
            app.close();
            app = null;
        }
    }

    @Test
    void admissionLimitsCheckoutBeforeTransactionWhileReadsKeepServingAndRecovers() throws Exception {
        app = bootApp(
                "--spring.datasource.hikari.maximum-pool-size=4",
                "--order.checkout.admission.enabled=true",
                "--order.checkout.admission.max-concurrent=2",
                "--order.checkout.admission.max-waiting=1",
                "--order.checkout.admission.acquire-timeout-ms=1500",
                "--order.checkout.admission.retry-after-seconds=1");
        seedFreshData();
        prepareFourCheckoutsOnFoodOne();

        var gate = app.getBean(CheckoutAdmissionGate.class);
        var registry = app.getBean(MeterRegistry.class);
        HikariPoolMXBean pool = app.getBean(HikariDataSource.class).getHikariPoolMXBean();
        String baseUrl = baseUrl(app);
        var tokens = app.getBean(TokenIssuer.class);
        var client = HttpClient.newHttpClient();

        int stockBefore = foodStock(1L);
        int ordersBefore = orderCount();

        try (Connection lockConn = adminDs.getConnection()) {
            lockConn.setAutoCommit(false);
            lockFoodRow(lockConn, 1L);

            // 1. Two checkouts enter TX and block on InnoDB lock, occupying 2 permits and 2 of 4 DB connections.
            CompletableFuture<HttpResponse<String>> c1 = asyncCheckout(client, baseUrl, customerToken(tokens, 4));
            CompletableFuture<HttpResponse<String>> c2 = asyncCheckout(client, baseUrl, customerToken(tokens, 101));
            waitUntil(() -> gate.inFlightCount() == 2 && pool.getActiveConnections() == 2);

            // 2. Third checkout waits in finite queue BEFORE opening a DB transaction or borrowing a connection.
            CompletableFuture<HttpResponse<String>> c3 = asyncCheckout(client, baseUrl, customerToken(tokens, 102));
            waitUntil(() -> gate.waitingCount() == 1);
            assertTrue(pool.getActiveConnections() <= 2);
            assertEquals(0, pool.getThreadsAwaitingConnection());

            // 3. Fourth checkout fails fast at admission with 503 CHECKOUT_OVERLOADED without touching DB.
            HttpResponse<String> overloaded = sendCheckout(client, baseUrl, customerToken(tokens, 103), Duration.ofSeconds(5));
            assertEquals(503, overloaded.statusCode());
            assertEquals("1", overloaded.headers().firstValue("Retry-After").orElse(""));
            assertEquals("no-store", overloaded.headers().firstValue("Cache-Control").orElse(""));
            assertEquals("CHECKOUT_OVERLOADED", codeOf(overloaded));

            // 4. Read APIs (Foods & Cart for another customer) continue serving 200 OK using remaining pool connections.
            HttpResponse<String> foodsRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/foods")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, foodsRes.statusCode());
            HttpResponse<String> cartRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/cart"))
                            .header("Authorization", "Bearer " + customerToken(tokens, 5))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cartRes.statusCode());

            // 5. Release external lock -> admitted + queued checkouts commit cleanly.
            Thread.sleep(30L);
            lockConn.rollback();

            assertEquals(201, c1.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(201, c2.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(201, c3.get(10, TimeUnit.SECONDS).statusCode());
        }

        assertEquals(2, gate.availablePermits());
        assertEquals(0, gate.inFlightCount());
        assertEquals(0, gate.waitingCount());
        var waitTimer = registry.get("checkout.admission.wait").timer();
        assertEquals(4L, waitTimer.count());
        assertTrue(waitTimer.totalTime(TimeUnit.MILLISECONDS) > 0.0);

        // Reconcile MySQL state: 3 orders created, 4 units deducted (customer 4 has 2, 101 has 1, 102 has 1), 103 cart intact.
        assertEquals(ordersBefore + 3, orderCount());
        assertEquals(stockBefore - 4, foodStock(1L));
        assertEquals(0, cartItemsCount(4L));
        assertEquals(0, cartItemsCount(101L));
        assertEquals(0, cartItemsCount(102L));
        assertEquals(1, cartItemsCount(103L));

        // 6. Follow-up checkout for customer 103 succeeds cleanly after surge recovery.
        HttpResponse<String> recovered = sendCheckout(client, baseUrl, customerToken(tokens, 103), Duration.ofSeconds(5));
        assertEquals(201, recovered.statusCode());
        assertEquals(stockBefore - 5, foodStock(1L));
        assertEquals(0, cartItemsCount(103L));
    }

    @Test
    void connectionAcquisitionTimeoutExhaustsPoolWithoutWritesAndRecovers() throws Exception {
        app = bootApp(
                "--spring.datasource.hikari.maximum-pool-size=1",
                "--spring.datasource.hikari.minimum-idle=1",
                "--spring.datasource.hikari.connection-timeout=250",
                "--order.checkout.admission.enabled=false");
        seedFreshData();

        var ds = app.getBean(HikariDataSource.class);
        String baseUrl = baseUrl(app);
        var tokens = app.getBean(TokenIssuer.class);
        var client = HttpClient.newHttpClient();

        int ordersBefore = orderCount();
        int stockBefore = foodStock(1L);
        int cartBefore = cartItemsCount(4L);

        try (Connection held = ds.getConnection()) {
            HttpResponse<String> checkoutRes = sendCheckout(client, baseUrl, customerToken(tokens, 4), Duration.ofSeconds(5));
            assertEquals(503, checkoutRes.statusCode());
            assertEquals("1", checkoutRes.headers().firstValue("Retry-After").orElse(""));
            assertEquals("DB_CONNECTION_TIMEOUT", codeOf(checkoutRes));

            HttpResponse<String> foodsRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/foods")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, foodsRes.statusCode());
            assertEquals("DB_CONNECTION_TIMEOUT", codeOf(foodsRes));
        }

        // Verify no partial writes occurred and system recovers immediately after pool connection is returned.
        assertEquals(ordersBefore, orderCount());
        assertEquals(stockBefore, foodStock(1L));
        assertEquals(cartBefore, cartItemsCount(4L));

        HttpResponse<String> recoveredFoods = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/foods")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, recoveredFoods.statusCode());

        HttpResponse<String> recoveredCheckout = sendCheckout(client, baseUrl, customerToken(tokens, 4), Duration.ofSeconds(5));
        assertEquals(201, recoveredCheckout.statusCode());
        assertEquals(ordersBefore + 1, orderCount());
        assertEquals(stockBefore - 2, foodStock(1L));
        assertEquals(0, cartItemsCount(4L));
    }

    @Test
    void jdbcSocketTimeoutAbortsWithoutPartialWritesAndRecovers() throws Exception {
        app = bootApp(
                "--spring.datasource.hikari.maximum-pool-size=4",
                "--spring.datasource.hikari.connection-timeout=5000",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=400",
                "--spring.jpa.properties.jakarta.persistence.query.timeout=10000",
                "--order.checkout.transaction-timeout-seconds=10");
        seedFreshData();

        String baseUrl = baseUrl(app);
        var tokens = app.getBean(TokenIssuer.class);
        var client = HttpClient.newHttpClient();

        int ordersBefore = orderCount();
        int stockBefore = foodStock(1L);
        int cartBefore = cartItemsCount(4L);

        try (Connection lockConn = adminDs.getConnection()) {
            lockConn.setAutoCommit(false);
            lockFoodRow(lockConn, 1L);

            HttpResponse<String> res = sendCheckout(client, baseUrl, customerToken(tokens, 4), Duration.ofSeconds(5));
            assertEquals(503, res.statusCode());
            assertEquals("1", res.headers().firstValue("Retry-After").orElse(""));
            assertEquals("DB_TIMEOUT", codeOf(res));

            lockConn.rollback();
        }

        assertEquals(ordersBefore, orderCount());
        assertEquals(stockBefore, foodStock(1L));
        assertEquals(cartBefore, cartItemsCount(4L));

        // Pool must evict timed-out socket and recover for subsequent reads and checkout.
        HttpResponse<String> foodsRes = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/foods")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, foodsRes.statusCode());

        HttpResponse<String> recovered = sendCheckout(client, baseUrl, customerToken(tokens, 4), Duration.ofSeconds(5));
        assertEquals(201, recovered.statusCode());
        assertEquals(ordersBefore + 1, orderCount());
        assertEquals(stockBefore - 2, foodStock(1L));
        assertEquals(0, cartItemsCount(4L));
    }

    @Test
    void transactionTimeoutRollsBackCleanlyAndPreservesStockAndCart() throws Exception {
        app = bootApp(
                "--spring.datasource.hikari.maximum-pool-size=4",
                "--spring.datasource.hikari.connection-timeout=5000",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=10000",
                "--spring.jpa.properties.jakarta.persistence.query.timeout=10000",
                "--order.checkout.transaction-timeout-seconds=1");
        seedFreshData();

        String baseUrl = baseUrl(app);
        var tokens = app.getBean(TokenIssuer.class);
        var client = HttpClient.newHttpClient();

        int ordersBefore = orderCount();
        int stockBefore = foodStock(1L);
        int cartBefore = cartItemsCount(4L);

        try (Connection lockConn = adminDs.getConnection()) {
            lockConn.setAutoCommit(false);
            lockFoodRow(lockConn, 1L);

            HttpResponse<String> res = sendCheckout(client, baseUrl, customerToken(tokens, 4), Duration.ofSeconds(5));
            assertEquals(503, res.statusCode());
            assertEquals("1", res.headers().firstValue("Retry-After").orElse(""));
            assertEquals("DB_TIMEOUT", codeOf(res));

            lockConn.rollback();
        }

        assertEquals(ordersBefore, orderCount());
        assertEquals(stockBefore, foodStock(1L));
        assertEquals(cartBefore, cartItemsCount(4L));

        HttpResponse<String> recovered = sendCheckout(client, baseUrl, customerToken(tokens, 4), Duration.ofSeconds(5));
        assertEquals(201, recovered.statusCode());
        assertEquals(ordersBefore + 1, orderCount());
        assertEquals(stockBefore - 2, foodStock(1L));
        assertEquals(0, cartItemsCount(4L));
    }

    @Test
    void httpClientTimeoutIsNotProofOfRollback() throws Exception {
        app = bootApp(
                "--spring.datasource.hikari.maximum-pool-size=4",
                "--spring.datasource.hikari.connection-timeout=5000",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=10000",
                "--spring.jpa.properties.jakarta.persistence.query.timeout=10000",
                "--order.checkout.transaction-timeout-seconds=10");
        seedFreshData();

        String baseUrl = baseUrl(app);
        var tokens = app.getBean(TokenIssuer.class);
        var client = HttpClient.newHttpClient();

        int ordersBefore = orderCount();
        int stockBefore = foodStock(1L);

        try (Connection lockConn = adminDs.getConnection()) {
            lockConn.setAutoCommit(false);
            lockFoodRow(lockConn, 1L);

            CompletableFuture<Void> delayedUnlock = CompletableFuture.runAsync(() -> {
                try {
                    Thread.sleep(450L);
                    lockConn.rollback();
                } catch (Exception ignored) {
                }
            });

            // Client cancels wait after 120ms, while server keeps running and commits once the row lock is released!
            assertThrows(HttpTimeoutException.class, () ->
                    sendCheckout(client, baseUrl, customerToken(tokens, 4), Duration.ofMillis(120)));

            delayedUnlock.get(5, TimeUnit.SECONDS);
        }

        // Poll MySQL directly to verify the server transaction actually committed despite the HTTP client timeout.
        waitUntil(() -> orderCount() == ordersBefore + 1);
        assertEquals(stockBefore - 2, foodStock(1L));
        assertEquals(0, cartItemsCount(4L));
    }

    private static ConfigurableApplicationContext bootApp(String... extraArgs) {
        List<String> args = new java.util.ArrayList<>(List.of(
                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                "--spring.datasource.username=" + MYSQL.getUsername(),
                "--spring.datasource.password=" + MYSQL.getPassword(),
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--auth.private-key-file=" + TestAuthKeys.privateKeyPath(),
                "--auth.public-key-file=" + TestAuthKeys.publicKeyPath()));
        args.addAll(List.of(extraArgs));
        return new SpringApplicationBuilder(Application.class)
                .profiles("test")
                .web(WebApplicationType.SERVLET)
                .run(args.toArray(String[]::new));
    }

    private static void seedFreshData() {
        for (String table : List.of("order_items", "orders", "cart_items", "carts", "foods", "categories", "users")) {
            db.update("DELETE FROM " + table);
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/seed.sql")).execute(Objects.requireNonNull(adminDs));
    }

    private static void prepareFourCheckoutsOnFoodOne() {
        db.update("INSERT INTO users (id, full_name, email, phone, password_hash, role, status, created_at, updated_at) "
                + "SELECT 101, 'Buyer 101', 'buyer101@byteme.example', '0900000101', password_hash, 'CUSTOMER', 'ACTIVE', created_at, updated_at FROM users WHERE id = 4");
        db.update("INSERT INTO users (id, full_name, email, phone, password_hash, role, status, created_at, updated_at) "
                + "SELECT 102, 'Buyer 102', 'buyer102@byteme.example', '0900000102', password_hash, 'CUSTOMER', 'ACTIVE', created_at, updated_at FROM users WHERE id = 4");
        db.update("INSERT INTO users (id, full_name, email, phone, password_hash, role, status, created_at, updated_at) "
                + "SELECT 103, 'Buyer 103', 'buyer103@byteme.example', '0900000103', password_hash, 'CUSTOMER', 'ACTIVE', created_at, updated_at FROM users WHERE id = 4");
        db.update("INSERT INTO carts (id, user_id, created_at, updated_at) VALUES (101, 101, NOW(), NOW()), (102, 102, NOW(), NOW()), (103, 103, NOW(), NOW())");
        db.update("INSERT INTO cart_items (id, cart_id, food_id, quantity, created_at, updated_at) VALUES (101, 101, 1, 1, NOW(), NOW()), (102, 102, 1, 1, NOW(), NOW()), (103, 103, 1, 1, NOW(), NOW())");
    }

    private static void lockFoodRow(Connection lockConn, long foodId) throws Exception {
        try (Statement st = lockConn.createStatement()) {
            st.execute("SELECT stock_quantity FROM foods WHERE id = " + foodId + " FOR UPDATE");
        }
    }

    private static CompletableFuture<HttpResponse<String>> asyncCheckout(HttpClient client, String baseUrl, String token) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return sendCheckout(client, baseUrl, token, Duration.ofSeconds(10));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static HttpResponse<String> sendCheckout(
            HttpClient client, String baseUrl, String token, Duration timeout) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/orders"))
                .timeout(timeout)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"orderType\":\"DINE_IN\",\"tableNumber\":\"A1\",\"paymentMethod\":\"CASH\"}"))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String customerToken(TokenIssuer tokens, long userId) {
        return tokens.issue(new AuthenticatedUser(Long.toString(userId), Role.CUSTOMER)).value();
    }

    private static String baseUrl(ConfigurableApplicationContext ctx) {
        return "http://127.0.0.1:" + ctx.getEnvironment().getRequiredProperty("local.server.port");
    }

    private static String codeOf(HttpResponse<String> response) throws Exception {
        JsonNode root = JSON.readTree(response.body());
        return root.path("code").asText();
    }

    private static int orderCount() {
        return Objects.requireNonNull(db.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
    }

    private static int foodStock(long foodId) {
        return Objects.requireNonNull(db.queryForObject(
                "SELECT stock_quantity FROM foods WHERE id = ?", Integer.class, foodId));
    }

    private static int cartItemsCount(long userId) {
        return Objects.requireNonNull(db.queryForObject(
                "SELECT COUNT(*) FROM cart_items ci JOIN carts c ON ci.cart_id = c.id WHERE c.user_id = ?",
                Integer.class, userId));
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition did not become true within 10s");
            }
            Thread.sleep(10L);
        }
    }
}
