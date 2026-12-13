package org.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

import org.example.dto.FoodDto;
import org.example.dto.FoodRequest;
import org.example.service.FoodService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class FoodIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("food_integration");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        TestAuthKeys.register(properties);
    }

    @Autowired
    JdbcTemplate db;
    @Autowired
    FoodService foodService;

    @BeforeEach
    void seed() {
        for (String table : List.of("order_items", "orders", "cart_items", "carts", "foods", "categories", "users"))
            db.update("DELETE FROM " + table);
        new ResourceDatabasePopulator(new ClassPathResource("db/seed.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
    }

    @Test
    void searchHandlesVietnameseCaseInsensitiveSubstringsAndEscapedWildcards() {
        // Case-insensitive & accent-sensitive Vietnamese matching without per-row LOWER().
        List<Long> phoLower = ids(foodService.searchFoods("phở", null));
        List<Long> phoUpper = ids(foodService.searchFoods("PHỞ", null));
        List<Long> phoMixed = ids(foodService.searchFoods("  Phở  ", null));
        assertEquals(List.of(1L, 2L), phoLower);
        assertEquals(phoLower, phoUpper);
        assertEquals(phoLower, phoMixed);
        // Accent-sensitive: "pho" without diacritics must not match "Phở".
        assertTrue(foodService.searchFoods("pho", null).isEmpty());

        // Substring inside a word still matches (preserving OpenAPI substring contract).
        assertEquals(List.of(1L, 2L), ids(foodService.searchFoods("hở", null)));

        // Matches description (including ACTIVE food with stock = 0: Chè sen id = 6) and Vietnamese Đ/đ.
        assertEquals(List.of(6L), ids(foodService.searchFoods("HẠT SEN", null)));
        List<Long> dauLower = ids(foodService.searchFoods("đậu", null));
        assertEquals(List.of(9L, 15L, 16L, 17L, 18L), dauLower);
        assertEquals(dauLower, ids(foodService.searchFoods("ĐẬU", null)));

        // Category filter scopes results and excludes INACTIVE items (Bánh flan id = 12).
        assertEquals(List.of(18L), ids(foodService.searchFoods("đậu", 6L)));
        assertTrue(foodService.searchFoods("flan", null).isEmpty());
        assertTrue(foodService.searchFoods("flan", 6L).isEmpty());

        // Escaped LIKE wildcards (%, _, !) match literals only.
        FoodDto promo = foodService.createFood(new FoodRequest(
                1L, "Combo 50%_off!", "Ưu đãi đặc biệt", new BigDecimal("50000.00"), null, 10, "ACTIVE"));
        foodService.createFood(new FoodRequest(
                1L, "Combo 50Xoff!", "Không khớp ký tự đại diện", new BigDecimal("50000.00"), null, 10, "ACTIVE"));
        assertEquals(List.of(promo.id()), ids(foodService.searchFoods("50%_off!", null)));
        assertEquals(List.of(promo.id()), ids(foodService.searchFoods("50%_off!", 1L)));
    }

    @Test
    void foodListingAndSearchUseCompositeIndexesOnLargerMenu() {
        db.update("""
                INSERT INTO categories (id, name, description)
                WITH RECURSIVE c(n) AS (SELECT 7 UNION ALL SELECT n + 1 FROM c WHERE n < 20)
                SELECT n, CONCAT('Danh mục mở rộng ', n), CONCAT('Mô tả ', n) FROM c
                """);
        db.update("""
                INSERT INTO foods (category_id, name, description, price, stock_quantity, status)
                WITH RECURSIVE
                    a(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM a WHERE n < 39),
                    b(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM b WHERE n < 50),
                    seq AS (SELECT a.n * 50 + b.n AS n FROM a CROSS JOIN b)
                SELECT
                    1 + (n % 20),
                    CASE
                        WHEN n % 25 = 0 THEN CONCAT('Phở đặc biệt #', n)
                        WHEN n % 7 = 0 THEN CONCAT('Bún chả #', n)
                        WHEN n % 5 = 0 THEN CONCAT('Sữa đậu nành #', n)
                        ELSE CONCAT('Món truyền thống #', n)
                    END,
                    CASE
                        WHEN n % 15 = 0 THEN CONCAT('Nước dùng ninh xương thơm ngon số ', n)
                        ELSE CONCAT('Món ăn chế biến trong ngày số ', n)
                    END,
                    25000 + (n % 50) * 1000,
                    10,
                    IF(n % 10 < 7, 'INACTIVE', 'ACTIVE')
                FROM seq
                """);
        db.execute("ANALYZE TABLE foods");

        // Functional parity between service methods and SQL ground truth (id ASC).
        assertEquals(
                db.queryForList("SELECT id FROM foods WHERE status = 'ACTIVE' ORDER BY id", Long.class),
                ids(foodService.getActiveFoods(null)));
        assertEquals(
                db.queryForList("SELECT id FROM foods WHERE category_id = 1 AND status = 'ACTIVE' ORDER BY id", Long.class),
                ids(foodService.getActiveFoods(1L)));
        assertEquals(
                db.queryForList("""
                        SELECT id FROM foods
                        WHERE status = 'ACTIVE' AND (name LIKE '%phở%' ESCAPE '!' OR description LIKE '%phở%' ESCAPE '!')
                        ORDER BY id""", Long.class),
                ids(foodService.searchFoods("PHỞ", null)));
        assertEquals(
                db.queryForList("""
                        SELECT id FROM foods
                        WHERE category_id = 1 AND status = 'ACTIVE'
                          AND (name LIKE '%phở%' ESCAPE '!' OR description LIKE '%phở%' ESCAPE '!')
                        ORDER BY id""", Long.class),
                ids(foodService.searchFoods("phở", 1L)));
        assertTrue(foodService.searchFoods("xyz_khong_co", 1L).isEmpty());

        // EXPLAIN plans confirm MySQL uses composite indexes without filesort or full table scan.
        String listByCategory = explainTree("SELECT * FROM foods WHERE category_id = 1 AND status = 'ACTIVE' ORDER BY id");
        assertTrue(listByCategory.contains("ix_foods_category_status_id"), listByCategory);
        assertFalse(listByCategory.contains("Sort:"), listByCategory);
        assertFalse(listByCategory.contains("Table scan"), listByCategory);

        String searchByCategory = explainTree("""
                SELECT * FROM foods
                WHERE category_id = 1 AND status = 'ACTIVE'
                  AND (name LIKE '%phở%' ESCAPE '!' OR description LIKE '%phở%' ESCAPE '!')
                ORDER BY id""");
        assertTrue(searchByCategory.contains("ix_foods_category_status_id"), searchByCategory);
        assertFalse(searchByCategory.contains("Sort:"), searchByCategory);
        assertFalse(searchByCategory.contains("Table scan"), searchByCategory);

        String listAllActive = explainTree("SELECT * FROM foods WHERE status = 'ACTIVE' ORDER BY id");
        assertTrue(listAllActive.contains("ix_foods_status_id"), listAllActive);
        assertFalse(listAllActive.contains("Sort:"), listAllActive);
        assertFalse(listAllActive.contains("Table scan"), listAllActive);

        String searchAllActive = explainTree("""
                SELECT * FROM foods
                WHERE status = 'ACTIVE'
                  AND (name LIKE '%phở%' ESCAPE '!' OR description LIKE '%phở%' ESCAPE '!')
                ORDER BY id""");
        assertTrue(searchAllActive.contains("ix_foods_status_id"), searchAllActive);
        assertFalse(searchAllActive.contains("Sort:"), searchAllActive);
        assertFalse(searchAllActive.contains("Table scan"), searchAllActive);
    }

    private static List<Long> ids(List<FoodDto> foods) {
        return foods.stream().map(FoodDto::id).toList();
    }

    private String explainTree(String sql) {
        return db.queryForObject("EXPLAIN FORMAT=TREE " + sql, String.class);
    }
}
