package org.example;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.output.MigrateResult;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.example.service.TokenIssuer;
import org.example.shared.api.AuthenticatedUser;
import org.example.shared.api.Role;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class DatabaseDesignTests {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("byteme_database_design");

    private static final Map<String, Long> COUNTS = Map.of(
            "users", 8L, "categories", 6L, "foods", 18L, "carts", 5L,
            "cart_items", 6L, "orders", 8L, "order_items", 16L);
    private static final Map<Long, BigDecimal> EXPECTED_TOTALS = Map.of(
            1001L, new BigDecimal("180000.00"), 1002L, new BigDecimal("77000.00"),
            1003L, new BigDecimal("126000.00"), 1004L, new BigDecimal("130000.00"),
            1005L, new BigDecimal("152000.00"), 1006L, new BigDecimal("90000.00"),
            1007L, new BigDecimal("110000.00"), 1008L, new BigDecimal("125000.00"));
    private static final Map<String, String> SNAPSHOTS = Map.of(
            "foods", "SELECT id, category_id, price, stock_quantity, status FROM foods ORDER BY id",
            "cart_items", "SELECT * FROM cart_items ORDER BY id",
            "order_items", "SELECT * FROM order_items ORDER BY id");

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate db;
    private static MigrateResult initialMigration;

    @BeforeAll
    static void migrateAndLoadSampleData() {
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        db = new JdbcTemplate(dataSource);
        initialMigration = flyway(dataSource).migrate();
        runScript(dataSource, "db/seed.sql");
    }

    @Test
    void sampleDataHasExpectedCountsAndHistoricalTotals() {
        assertEquals(4, initialMigration.migrationsExecuted);
        EXPECTED_TOTALS.forEach((id, amount) -> assertEquals(0, amount.compareTo(total(db, id))));
        COUNTS.forEach((table, count) -> assertEquals(count,
                db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class), table));
        assertEquals(Set.of("CUSTOMER", "EMPLOYEE", "ADMIN"), values("SELECT DISTINCT role FROM users"));
        assertEquals(Set.of("PENDING", "CONFIRMED", "PROCESSING", "SHIPPING", "COMPLETED", "CANCELLED"),
                values("SELECT DISTINCT status FROM orders"));
        assertEquals(Set.of("1002:CONFIRMED", "1003:PROCESSING", "1005:COMPLETED", "1006:CANCELLED"),
                values("SELECT CONCAT(id, ':', status) FROM orders WHERE order_type = 'DINE_IN'"));
        assertEquals(Set.of("1001:PENDING", "1004:SHIPPING", "1007:COMPLETED", "1008:PENDING"),
                values("SELECT CONCAT(id, ':', status) FROM orders WHERE order_type = 'DELIVERY'"));
    }

    @Test
    void demoPasswordsAreBcryptHashes() {
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        for (String hash : db.queryForList("SELECT password_hash FROM users", String.class)) {
            assertEquals(60, hash.length());
            assertTrue(encoder.matches("ByteMeDemo!2026", hash));
            assertFalse(encoder.matches("wrong-password", hash));
        }
    }

    @Test
    void namesAndAccountIdentifiersCannotBeDuplicated() {
        rollback(jdbc -> {
            reject(jdbc, "UPDATE users SET email = UPPER('admin@byteme.example') WHERE id = 2");
            reject(jdbc, "UPDATE users SET phone = '0900000001' WHERE id = 2");
            reject(jdbc, "INSERT INTO categories (name) VALUES ('CƠM')");
            reject(jdbc, "UPDATE categories SET name = 'CƠM' WHERE id = 3");
            reject(jdbc, """
                    INSERT INTO foods (category_id, name, price)
                    SELECT 2, UPPER(name), price FROM foods WHERE id = 1
                    """);
            jdbc.update("INSERT INTO categories (name) VALUES ('Com')");
        });
    }

    @Test
    void cartLinesAndReferencesStayConsistent() {
        rollback(jdbc -> {
            reject(jdbc, "INSERT INTO carts (user_id) VALUES (4)");
            reject(jdbc, "INSERT INTO cart_items (cart_id, food_id, quantity) VALUES (1, 1, 1)");
            reject(jdbc, """
                    INSERT INTO order_items (order_id, food_id, food_name, unit_price, quantity)
                    SELECT order_id, food_id, food_name, unit_price, quantity FROM order_items WHERE id = 1
                    """);
            reject(jdbc, "UPDATE foods SET category_id = 9223372036854775807 WHERE id = 1");
            reject(jdbc, "UPDATE cart_items SET food_id = 9223372036854775807 WHERE id = 1");
            reject(jdbc, "UPDATE orders SET user_id = 9223372036854775807 WHERE id = 1001");
            reject(jdbc, "DELETE FROM foods WHERE id = 1");
            reject(jdbc, "DELETE FROM orders WHERE id = 1001");
            jdbc.update("DELETE FROM carts WHERE id = 1");
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE cart_id = 1", Long.class));
            assertEquals(3L, jdbc.queryForObject("SELECT COUNT(*) FROM cart_items", Long.class));
            assertEquals(16L, jdbc.queryForObject("SELECT COUNT(*) FROM order_items", Long.class));
        });
    }

    @Test
    void invalidUserEnumsAndMissingOrderTypeAreRejected() {
        rollback(jdbc -> {
            for (String sql : List.of(
                    "UPDATE users SET role = 'customer' WHERE id = 4",
                    "UPDATE users SET role = 'MANAGER' WHERE id = 4",
                    "UPDATE users SET status = 'UNKNOWN' WHERE id = 4",
                    "UPDATE orders SET order_type = NULL WHERE id = 1001")) {
                reject(jdbc, sql);
            }
        });
    }

    @Test
    void numericAndDomainCheckConstraintsRejectInvalidData() {
        rollback(jdbc -> {
            for (String sql : List.of(
                    // categories
                    "INSERT INTO categories (name) VALUES ('')",
                    "INSERT INTO categories (name) VALUES ('   ')",
                    // foods: stock >= 0, price > 0, non-blank name, valid status
                    "UPDATE foods SET stock_quantity = -1 WHERE id = 1",
                    "UPDATE foods SET price = 0 WHERE id = 1",
                    "UPDATE foods SET price = -1000.00 WHERE id = 1",
                    "UPDATE foods SET name = '   ' WHERE id = 1",
                    "UPDATE foods SET status = 'DELETED' WHERE id = 1",
                    "UPDATE foods SET status = 'active' WHERE id = 1",
                    // cart_items: quantity > 0
                    "UPDATE cart_items SET quantity = 0 WHERE id = 1",
                    "UPDATE cart_items SET quantity = -2 WHERE id = 1",
                    // order_items: quantity > 0, unit_price > 0, non-blank snapshot name
                    "UPDATE order_items SET quantity = 0 WHERE id = 1",
                    "UPDATE order_items SET quantity = -1 WHERE id = 1",
                    "UPDATE order_items SET unit_price = 0 WHERE id = 1",
                    "UPDATE order_items SET unit_price = -500.00 WHERE id = 1",
                    "UPDATE order_items SET food_name = '   ' WHERE id = 1",
                    // orders: enums, orderType/status/payment/fulfillment/timestamp invariants
                    "UPDATE orders SET status = 'UNKNOWN' WHERE id = 1001",
                    "UPDATE orders SET order_type = 'TAKEAWAY' WHERE id = 1001",
                    "UPDATE orders SET payment_method = 'CARD' WHERE id = 1001",
                    "UPDATE orders SET status = 'SHIPPING' WHERE id = 1003",
                    "UPDATE orders SET payment_method = 'COD' WHERE id = 1002",
                    "UPDATE orders SET payment_method = 'CASH' WHERE id = 1001",
                    "UPDATE orders SET table_number = '   ' WHERE id = 1002",
                    "UPDATE orders SET table_number = 'B01' WHERE id = 1001",
                    "UPDATE orders SET shipping_address = '123 Demo' WHERE id = 1002",
                    "UPDATE orders SET recipient_name = '   ' WHERE id = 1001",
                    "UPDATE orders SET confirmed_by = NULL WHERE id = 1002",
                    "UPDATE orders SET completed_at = NULL WHERE id = 1005",
                    "UPDATE orders SET cancelled_at = NULL WHERE id = 1006",
                    "UPDATE orders SET completed_at = '2026-09-29 07:20:00' WHERE id = 1006")) {
                reject(jdbc, sql);
            }
            // Boundary valid value: ACTIVE food with stock_quantity = 0 is allowed.
            jdbc.update("UPDATE foods SET stock_quantity = 0 WHERE id = 1");
            assertEquals(0, jdbc.queryForObject("SELECT stock_quantity FROM foods WHERE id = 1", Integer.class));
        });
    }

    @Test
    void orderTypeIsExplicitAndSupportedPaymentsAreAccepted() {
        rollback(jdbc -> {
            reject(jdbc, """
                    INSERT INTO orders (user_id, recipient_name, shipping_phone, shipping_address, payment_method)
                    VALUES (4, 'Demo recipient', '0900000004', 'Demo address', 'COD')
                    """);
            for (String method : List.of("CASH", "BANK_TRANSFER")) {
                jdbc.update("""
                        INSERT INTO orders (user_id, order_type, table_number, payment_method)
                        VALUES (4, 'DINE_IN', 'B01', ?)
                        """, method);
            }
            for (String method : List.of("COD", "BANK_TRANSFER")) {
                jdbc.update("""
                        INSERT INTO orders (user_id, order_type, recipient_name, shipping_phone, shipping_address, payment_method)
                        VALUES (4, 'DELIVERY', 'Demo recipient', '0900000004', 'Demo address', ?)
                        """, method);
            }
            long orderId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            assertEquals(0, total(jdbc, orderId).signum());
            jdbc.update("""
                    INSERT INTO order_items (order_id, food_id, food_name, unit_price, quantity)
                    VALUES (?, 1, 'Tên lúc đặt', 12345.50, 2)
                    """, orderId);
            assertEquals(0, new BigDecimal("24691.00").compareTo(total(jdbc, orderId)));
        });
    }

    @Test
    void totalsFollowItemChangesWithoutUpdatingTheHeader() {
        rollback(jdbc -> {
            BigDecimal oldTotal = total(jdbc, 1001);
            jdbc.update("UPDATE order_items SET quantity = quantity + 1 WHERE id = 1");
            assertEquals(0, oldTotal.add(new BigDecimal("65000.00")).compareTo(total(jdbc, 1001)));
            jdbc.update("DELETE FROM order_items WHERE id = 1");
            assertEquals(0, oldTotal.subtract(new BigDecimal("130000.00")).compareTo(total(jdbc, 1001)));
        });
    }

    @Test
    void changingTheMenuPreservesOrderSnapshotsAndTotals() {
        rollback(jdbc -> {
            List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM order_items ORDER BY id");
            BigDecimal oldTotal = total(jdbc, 1001);
            jdbc.update("UPDATE foods SET name = 'Tên món mới', price = price + 1000 WHERE id = 1");
            assertEquals(items, jdbc.queryForList("SELECT * FROM order_items ORDER BY id"));
            assertEquals(oldTotal, total(jdbc, 1001));
        });
    }

    @Test
    void flywayMigrationHistoryIsRecordedAndRerunIsIdempotent() {
        var before = snapshots(db);
        List<Map<String, Object>> history = db.queryForList(
                "SELECT version, type, success FROM flyway_schema_history ORDER BY installed_rank");
        assertEquals(4, history.size());
        assertEquals("1", history.get(0).get("version"));
        assertEquals("SQL", history.get(0).get("type"));
        assertEquals(Boolean.TRUE, history.get(0).get("success"));
        assertEquals("2", history.get(1).get("version"));
        assertEquals("SQL", history.get(1).get("type"));
        assertEquals(Boolean.TRUE, history.get(1).get("success"));
        assertEquals("3", history.get(2).get("version"));
        assertEquals("SQL", history.get(2).get("type"));
        assertEquals(Boolean.TRUE, history.get(2).get("success"));
        assertEquals("4", history.get(3).get("version"));
        assertEquals("SQL", history.get(3).get("type"));
        assertEquals(Boolean.TRUE, history.get(3).get("success"));

        MigrateResult rerun = flyway(dataSource).migrate();
        assertEquals(0, rerun.migrationsExecuted);
        assertEquals(before, snapshots(db));
        assertEquals(0, new BigDecimal("180000.00").compareTo(total(db, 1001)));
    }

    @Test
    void orderListingCompositeIndexesExistAndRedundantUserFkIndexIsDropped() {
        assertOrderListingIndexes(db);
    }

    @Test
    void foodCatalogCompositeIndexesExistAndRedundantCategoryFkIndexIsDropped() {
        assertFoodCatalogIndexes(db);
    }

    @Test
    void upgradesExistingPhase1DatabasePreservingSnapshotsAndTotals() {
        DriverManagerDataSource legacyDs = createIsolatedDatabase("byteme_phase1_upgrade");
        JdbcTemplate legacyDb = new JdbcTemplate(legacyDs);

        // Simulate an existing Phase 1 database created without Flyway history.
        runScript(legacyDs, "db/migration/V1__baseline_schema.sql");
        runScript(legacyDs, "db/seed.sql");
        var beforeSnapshots = snapshots(legacyDb);

        MigrateResult upgraded = flyway(legacyDs).migrate();
        assertEquals(3, upgraded.migrationsExecuted);
        assertEquals("4", upgraded.targetSchemaVersion);

        List<Map<String, Object>> history = legacyDb.queryForList(
                "SELECT version, type, success FROM flyway_schema_history ORDER BY installed_rank");
        assertEquals(4, history.size());
        assertEquals("1", history.get(0).get("version"));
        assertEquals("BASELINE", history.get(0).get("type"));
        assertEquals(Boolean.TRUE, history.get(0).get("success"));
        assertEquals("2", history.get(1).get("version"));
        assertEquals("SQL", history.get(1).get("type"));
        assertEquals(Boolean.TRUE, history.get(1).get("success"));
        assertEquals("3", history.get(2).get("version"));
        assertEquals("SQL", history.get(2).get("type"));
        assertEquals(Boolean.TRUE, history.get(2).get("success"));
        assertEquals("4", history.get(3).get("version"));
        assertEquals("SQL", history.get(3).get("type"));
        assertEquals(Boolean.TRUE, history.get(3).get("success"));

        // Existing rows, order snapshots, and historical order totals remain untouched.
        assertEquals(beforeSnapshots, snapshots(legacyDb));
        COUNTS.forEach((table, count) -> assertEquals(count,
                legacyDb.queryForObject("SELECT COUNT(*) FROM " + table, Long.class), table));
        EXPECTED_TOTALS.forEach((id, amount) -> assertEquals(0, amount.compareTo(total(legacyDb, id))));

        // New V2 CHECK constraints and V3/V4 composite indexes are active after upgrade.
        reject(legacyDb, "UPDATE foods SET stock_quantity = -1 WHERE id = 1");
        reject(legacyDb, "UPDATE cart_items SET quantity = 0 WHERE id = 1");
        reject(legacyDb, "UPDATE order_items SET unit_price = 0 WHERE id = 1");
        assertOrderListingIndexes(legacyDb);
        assertFoodCatalogIndexes(legacyDb);
        reject(legacyDb, "UPDATE orders SET user_id = 9223372036854775807 WHERE id = 1001");
        reject(legacyDb, "UPDATE foods SET category_id = 9223372036854775807 WHERE id = 1");

        // Re-running Flyway and booting Spring Boot with Hibernate ddl-auto=validate both succeed.
        assertEquals(0, flyway(legacyDs).migrate().migrationsExecuted);
        try (ConfigurableApplicationContext ctx = bootApp(legacyDs.getUrl(), true)) {
            assertTrue(ctx.isRunning());
        }
    }

    @Test
    void upgradeFailsFastWhenLegacyPhase1DataViolatesCheckConstraints() {
        DriverManagerDataSource dirtyDs = createIsolatedDatabase("byteme_phase1_dirty");
        JdbcTemplate dirtyDb = new JdbcTemplate(dirtyDs);

        runScript(dirtyDs, "db/migration/V1__baseline_schema.sql");
        runScript(dirtyDs, "db/seed.sql");
        // Phase 1 schema allowed negative stock because foods had no CHECK constraint.
        dirtyDb.update("UPDATE foods SET stock_quantity = -5 WHERE id = 1");

        FlywayException error = assertThrows(FlywayException.class, () -> flyway(dirtyDs).migrate());
        SQLException cause = findCause(error, SQLException.class);
        assertNotNull(cause, "Expected MySQL SQLException cause, got: " + error.getMessage());
        assertEquals(3819, cause.getErrorCode(), cause.getMessage());
    }

    @Test
    void hibernateValidateDetectsSchemaDriftOnStartup() {
        DriverManagerDataSource driftDs = createIsolatedDatabase("byteme_schema_drift");
        JdbcTemplate driftDb = new JdbcTemplate(driftDs);
        flyway(driftDs).migrate();
        // Simulate schema drift where MySQL is missing a column mapped by Food entity.
        driftDb.execute("ALTER TABLE foods DROP COLUMN stock_quantity");

        Exception failure = assertThrows(Exception.class, () -> {
            try (ConfigurableApplicationContext ignored = bootApp(driftDs.getUrl(), false)) {
                fail("Spring Boot startup should fail when Hibernate validate detects missing column");
            }
        });
        SchemaManagementException schemaError = findCause(failure, SchemaManagementException.class);
        assertNotNull(schemaError, "Expected Hibernate SchemaManagementException, got: " + failure);
        assertTrue(schemaError.getMessage().contains("stock_quantity"), schemaError.getMessage());
    }

    @Test
    void sampleDataCannotBeLoadedTwice() {
        var before = snapshots(db);
        assertThrows(DataAccessException.class, () -> runScript(dataSource, "db/seed.sql"));
        assertEquals(before, snapshots(db));
        COUNTS.forEach((table, count) -> assertEquals(count,
                db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class), table));
    }

    private static void assertOrderListingIndexes(JdbcTemplate target) {
        assertEquals(
                List.of("user_id:A", "created_at:D", "id:D"),
                target.queryForList("""
                        SELECT CONCAT(COLUMN_NAME, ':', COALESCE(COLLATION, ''))
                        FROM INFORMATION_SCHEMA.STATISTICS
                        WHERE TABLE_SCHEMA = DATABASE()
                          AND TABLE_NAME = 'orders'
                          AND INDEX_NAME = 'ix_orders_user_created'
                        ORDER BY SEQ_IN_INDEX
                        """, String.class));
        assertEquals(
                List.of("status:A", "created_at:D", "id:D"),
                target.queryForList("""
                        SELECT CONCAT(COLUMN_NAME, ':', COALESCE(COLLATION, ''))
                        FROM INFORMATION_SCHEMA.STATISTICS
                        WHERE TABLE_SCHEMA = DATABASE()
                          AND TABLE_NAME = 'orders'
                          AND INDEX_NAME = 'ix_orders_status_created'
                        ORDER BY SEQ_IN_INDEX
                        """, String.class));
        assertEquals(0, target.queryForObject("""
                SELECT COUNT(*)
                FROM INFORMATION_SCHEMA.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'orders'
                  AND INDEX_NAME = 'fk_orders_user'
                """, Integer.class));
        assertEquals(1, target.queryForObject("""
                SELECT COUNT(*)
                FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'orders'
                  AND CONSTRAINT_NAME = 'fk_orders_user'
                  AND CONSTRAINT_TYPE = 'FOREIGN KEY'
                """, Integer.class));
    }

    private static void assertFoodCatalogIndexes(JdbcTemplate target) {
        assertEquals(
                List.of("category_id:A", "status:A", "id:A"),
                target.queryForList("""
                        SELECT CONCAT(COLUMN_NAME, ':', COALESCE(COLLATION, ''))
                        FROM INFORMATION_SCHEMA.STATISTICS
                        WHERE TABLE_SCHEMA = DATABASE()
                          AND TABLE_NAME = 'foods'
                          AND INDEX_NAME = 'ix_foods_category_status_id'
                        ORDER BY SEQ_IN_INDEX
                        """, String.class));
        assertEquals(
                List.of("status:A", "id:A"),
                target.queryForList("""
                        SELECT CONCAT(COLUMN_NAME, ':', COALESCE(COLLATION, ''))
                        FROM INFORMATION_SCHEMA.STATISTICS
                        WHERE TABLE_SCHEMA = DATABASE()
                          AND TABLE_NAME = 'foods'
                          AND INDEX_NAME = 'ix_foods_status_id'
                        ORDER BY SEQ_IN_INDEX
                        """, String.class));
        assertEquals(0, target.queryForObject("""
                SELECT COUNT(*)
                FROM INFORMATION_SCHEMA.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'foods'
                  AND INDEX_NAME = 'fk_foods_category'
                """, Integer.class));
        assertEquals(1, target.queryForObject("""
                SELECT COUNT(*)
                FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'foods'
                  AND CONSTRAINT_NAME = 'fk_foods_category'
                  AND CONSTRAINT_TYPE = 'FOREIGN KEY'
                """, Integer.class));
    }

    private static Flyway flyway(DriverManagerDataSource target) {
        return Flyway.configure()
                .dataSource(target)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .baselineDescription("phase-1-baseline")
                .validateOnMigrate(true)
                .load();
    }

    @Test
    void productionMigratesWithSeparateUserAndBlocksDocs(@TempDir Path secrets) throws Exception {
        var target = createIsolatedDatabase("byteme_production");
        var admin = new JdbcTemplate(new DriverManagerDataSource(target.getUrl(), "root", MYSQL.getPassword()));
        admin.execute("CREATE USER 'runtime'@'%' IDENTIFIED BY 'runtime-test-only'");
        admin.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON byteme_production.* TO 'runtime'@'%'");
        Files.writeString(secrets.resolve("runtime-password"), "runtime-test-only");
        Files.writeString(secrets.resolve("migration-password"), MYSQL.getPassword());
        Files.copy(Path.of(TestAuthKeys.privateKeyPath()), secrets.resolve("private.pem"));
        Files.copy(Path.of(TestAuthKeys.publicKeyPath()), secrets.resolve("public.pem"));

        try (var app = new SpringApplicationBuilder(Application.class).profiles("prod").run(
                "--server.port=0", "--server.address=127.0.0.1", "--BYTEME_SECRETS_DIR=" + secrets,
                "--management.server.port=0", "--management.server.address=127.0.0.1",
                "--management.endpoints.web.exposure.include=health,metrics",
                "--DB_URL=" + target.getUrl(), "--DB_USERNAME=runtime", "--FLYWAY_USER=" + MYSQL.getUsername())) {
            var runtime = app.getBean(JdbcTemplate.class);
            assertEquals("runtime", runtime.queryForObject("SELECT SUBSTRING_INDEX(CURRENT_USER(), '@', 1)", String.class));
            assertEquals(initialMigration.migrationsExecuted, admin.queryForObject(
                    "SELECT COUNT(*) FROM flyway_schema_history WHERE success AND installed_by = ?",
                    Integer.class, MYSQL.getUsername()));
            assertThrows(DataAccessException.class, () -> runtime.execute("CREATE TABLE forbidden (id INT)"));

            String base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
            var client = HttpClient.newHttpClient();
            var discard = HttpResponse.BodyHandlers.discarding();
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + "/api/foods")).build(), discard).statusCode());
            String token = app.getBean(TokenIssuer.class).issue(new AuthenticatedUser("1", Role.ADMIN)).value();
            String management = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.management.port");
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(management + "/actuator/health"))
                    .build(), discard).statusCode());
            for (String name : List.of("hikaricp.connections.pending", "http.server.requests")) {
                URI uri = URI.create(management + "/actuator/metrics/" + name);
                assertEquals(401, client.send(HttpRequest.newBuilder(uri).build(), discard).statusCode());
                for (Role role : Role.values()) {
                    String jwt = app.getBean(TokenIssuer.class).issue(new AuthenticatedUser("4", role)).value();
                    var request = HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + jwt).build();
                    assertEquals(role == Role.ADMIN ? 200 : 403, client.send(request, discard).statusCode(),
                            role + " " + name);
                }
            }
            for (String path : List.of("/actuator/metrics", "/actuator/metrics/jvm.memory.used", "/actuator/env")) {
                var request = HttpRequest.newBuilder(URI.create(management + path))
                        .header("Authorization", "Bearer " + token).build();
                assertEquals(403, client.send(request, discard).statusCode(), path);
            }
            for (String path : List.of("/swagger-ui.html", "/swagger-ui/index.html", "/swagger-ui/swagger-ui-bundle.js",
                    "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config", "/openapi.yaml",
                    "/webjars/swagger-ui/index.html")) {
                var request = HttpRequest.newBuilder(URI.create(base + path));
                assertEquals(401, client.send(request.build(), discard).statusCode(), path);
                assertEquals(403, client.send(request.header("Authorization", "Bearer " + token).build(), discard)
                        .statusCode(), path);
            }
        }
    }

    private static DriverManagerDataSource createIsolatedDatabase(String name) {
        String rootUrl = MYSQL.getJdbcUrl().replace("/byteme_database_design", "/mysql");
        DriverManagerDataSource rootDs = new DriverManagerDataSource(rootUrl, "root", MYSQL.getPassword());
        JdbcTemplate rootJdbc = new JdbcTemplate(rootDs);
        rootJdbc.execute("DROP DATABASE IF EXISTS `" + name + "`");
        rootJdbc.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_ci");
        rootJdbc.execute("GRANT ALL PRIVILEGES ON `" + name + "`.* TO '" + MYSQL.getUsername() + "'@'%'");
        rootJdbc.execute("FLUSH PRIVILEGES");
        String dbUrl = MYSQL.getJdbcUrl().replace("/byteme_database_design", "/" + name);
        return new DriverManagerDataSource(dbUrl, MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static ConfigurableApplicationContext bootApp(String jdbcUrl, boolean flywayEnabled) {
        return new SpringApplicationBuilder(Application.class)
                .profiles("test")
                .web(WebApplicationType.SERVLET)
                .run(
                        "--spring.datasource.url=" + jdbcUrl,
                        "--spring.datasource.username=" + MYSQL.getUsername(),
                        "--spring.datasource.password=" + MYSQL.getPassword(),
                        "--spring.flyway.enabled=" + flywayEnabled,
                        "--server.port=0",
                        "--auth.private-key-file=" + TestAuthKeys.privateKeyPath(),
                        "--auth.public-key-file=" + TestAuthKeys.publicKeyPath());
    }

    private static void runScript(DriverManagerDataSource target, String path) {
        new ResourceDatabasePopulator(new ClassPathResource(path)).execute(target);
    }

    private static Map<String, List<Map<String, Object>>> snapshots(JdbcTemplate target) {
        Map<String, List<Map<String, Object>>> result = new HashMap<>();
        SNAPSHOTS.forEach((table, sql) -> result.put(table, target.queryForList(sql)));
        return result;
    }

    private static Set<String> values(String sql) {
        return Set.copyOf(db.queryForList(sql, String.class));
    }

    private static BigDecimal total(JdbcTemplate target, long orderId) {
        return target.queryForObject("SELECT COALESCE(SUM(unit_price * quantity), 0) FROM order_items WHERE order_id = ?",
                BigDecimal.class, orderId);
    }

    private static void rollback(Consumer<JdbcTemplate> action) {
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            status.setRollbackOnly();
            action.accept(db);
        });
    }

    private static void reject(JdbcTemplate jdbc, String sql, Object... arguments) {
        DataAccessException failure = assertThrows(DataAccessException.class, () -> jdbc.update(sql, arguments), sql);
        SQLException cause = assertInstanceOf(SQLException.class, failure.getMostSpecificCause());
        assertTrue((cause.getSQLState() != null && cause.getSQLState().startsWith("23"))
                || Set.of(3819, 1265, 1364, 1366).contains(cause.getErrorCode()), failure.getMessage());
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
        }
        return null;
    }
}
