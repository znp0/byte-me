package org.example;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.sql.Connection;
import java.sql.SQLException;
import org.example.service.FoodService;
import org.hibernate.Session;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.minimum-idle=1"
})
@ActiveProfiles("test")
@Testcontainers
class JdbcTransactionIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("jdbc_transactions");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        TestAuthKeys.register(properties);
    }

    @Autowired HikariDataSource source;
    @Autowired FoodService foods;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;
    @PersistenceContext EntityManager entityManager;
    JdbcTemplate observer;

    @BeforeEach
    void seed() {
        var independent = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        observer = new JdbcTemplate(independent);
        for (String table : new String[]{"order_items", "orders", "cart_items", "carts", "foods", "categories", "users"}) {
            observer.update("DELETE FROM " + table);
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/seed.sql")).execute(independent);
    }

    @Test
    void managedWritesAreInvisibleUntilCommitAndReadOnlyConnectionCanBeReusedForWriting() throws Exception {
        long connection = cleanConnection();
        foods.getActiveFoods(null); // Spring sets then resets read-only on this same physical connection.
        assertEquals(connection, cleanConnection());
        int before = stock();
        transactions.executeWithoutResult(status -> {
            assertEquals(connection, transactionConnection());
            foods.reserveStock(1, 2);
            entityManager.flush();
            jdbc.update("INSERT INTO categories (id, name) VALUES (99, 'Committed JDBC')");
            assertEquals(before - 2, jdbc.queryForObject("SELECT stock_quantity FROM foods WHERE id = 1", Integer.class));
            assertEquals(before, stock());
            assertEquals(0, categoryCount());
        });
        assertEquals(before - 2, stock());
        assertEquals(1, categoryCount());
        assertEquals(connection, cleanConnection());
    }

    @Test
    void flushedJpaAndJdbcWritesRollBackTogetherAndNextTransactionCommits() throws Exception {
        long connection = cleanConnection();
        int before = stock();
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            assertEquals(connection, transactionConnection());
            foods.reserveStock(1, 2);
            entityManager.flush();
            jdbc.update("INSERT INTO categories (id, name) VALUES (99, 'Rolled back JDBC')");
            throw new IllegalStateException("failure after database writes");
        }));
        assertEquals(before, stock());
        assertEquals(0, categoryCount());
        assertEquals(connection, cleanConnection());
        foods.reserveStock(1, 1);
        assertEquals(before - 1, stock());
        assertEquals(connection, cleanConnection());
    }

    @Test
    void closingUncommittedConnectionRollsBackAndRestoresIsolationReadOnlyAndAutocommit() throws Exception {
        long connection = cleanConnection();
        try (var borrowed = source.getConnection()) {
            borrowed.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try (var statement = borrowed.createStatement()) {
                statement.executeUpdate("INSERT INTO categories (id, name) VALUES (99, 'Uncommitted JDBC')");
            }
        }
        assertEquals(0, categoryCount());
        assertEquals(connection, cleanConnection());
        try (var borrowed = source.getConnection()) {
            borrowed.setAutoCommit(true);
            borrowed.setReadOnly(true);
        }
        assertEquals(connection, cleanConnection());
        foods.reserveStock(1, 1);
        assertEquals(connection, cleanConnection());
    }

    @Test
    void reusedPreparedStatementsKeepParametersSeparateAcrossCommitAndRollback() throws Exception {
        long connection = cleanConnection();
        var first = foods.getFoodById(1L);
        var second = foods.getFoodById(2L);
        assertNotEquals(first, second);
        for (int i = 0; i < 5; i++) {
            assertEquals(first, foods.getFoodById(1L));
            assertEquals(second, foods.getFoodById(2L));
            transactions.executeWithoutResult(status -> {
                foods.reserveStock(1, 1);
                entityManager.flush();
                status.setRollbackOnly();
            });
        }
        assertEquals(first, foods.getFoodById(1L));
        assertEquals(connection, cleanConnection());
    }

    private long transactionConnection() {
        return entityManager.unwrap(Session.class).doReturningWork(connection -> {
            assertFalse(connection.getAutoCommit());
            return id(connection);
        });
    }

    private long cleanConnection() throws SQLException {
        try (var connection = source.getConnection()) {
            assertFalse(connection.getAutoCommit());
            assertFalse(connection.isReadOnly());
            assertEquals(Connection.TRANSACTION_REPEATABLE_READ, connection.getTransactionIsolation());
            // Verify server state too: driver-local getters must not hide a leaked setting.
            try (var statement = connection.createStatement(); var result = statement.executeQuery(
                    "SELECT CONNECTION_ID(), @@session.autocommit, @@session.transaction_read_only, "
                            + "@@session.transaction_isolation, @@session.time_zone")) {
                assertTrue(result.next());
                assertEquals(0, result.getInt(2));
                assertEquals(0, result.getInt(3));
                assertEquals("REPEATABLE-READ", result.getString(4));
                assertEquals("+00:00", result.getString(5));
                return result.getLong(1);
            }
        }
    }

    private static long id(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT CONNECTION_ID()")) {
            assertTrue(result.next());
            return result.getLong(1);
        }
    }

    private int stock() {
        return observer.queryForObject("SELECT stock_quantity FROM foods WHERE id = 1", Integer.class);
    }

    private int categoryCount() {
        return observer.queryForObject("SELECT COUNT(*) FROM categories WHERE id = 99", Integer.class);
    }
}
