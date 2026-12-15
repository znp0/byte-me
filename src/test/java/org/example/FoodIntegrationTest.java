package org.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import org.example.common.BusinessException;
import org.example.dto.FoodDto;
import org.example.dto.FoodRequest;
import org.example.service.FoodService;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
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

    JdbcTemplate db;
    @Autowired
    FoodService foodService;
    @Autowired
    EntityManagerFactory factory;
    @Autowired
    MockMvc http;
    @Autowired
    ObjectMapper json;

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
    void smallMenuReadsReturnEveryFieldWithoutLoadingEntities() {
        db.update("UPDATE foods SET description = NULL, image_url = 'https://example.test/pho.png', "
                + "price = 12345.67, stock_quantity = 0 WHERE id = 1");
        var active = expectedFoods("status = 'ACTIVE'");
        assertEquals(active, readWithCost(1, () -> foodService.getActiveFoods(null)));
        assertEquals(expectedFoods("category_id = 1 AND status = 'ACTIVE'"),
                readWithCost(1, () -> foodService.getActiveFoods(1L)));
        assertEquals(expectedFoods("status = 'ACTIVE' AND name LIKE '%Phở%'"),
                readWithCost(1, () -> foodService.searchFoods(" Phở ", null)));
        assertEquals(expectedFoods("category_id = 1 AND status = 'ACTIVE' AND name LIKE '%Phở%'"),
                readWithCost(1, () -> foodService.searchFoods("PHỞ", 1L)));
        FoodDto expected = active.getFirst();
        assertEquals(expected, readWithCost(1, () -> foodService.getFoodById(1L)));
        assertEquals(expected, readWithCost(1, () -> foodService.getAvailableFood(1L)));

        // Batch reads include INACTIVE food, omit missing IDs and tolerate duplicates.
        var expectedBatch = expectedFoods("id IN (1, 12)");
        var batch = readWithCost(1, () -> foodService.findByIds(List.of(1L, 12L, 999L, 1L)));
        assertEquals(Set.of(1L, 12L), batch.keySet());
        expectedBatch.forEach(food -> assertEquals(food, batch.get(food.id())));
    }

    @Test
    void emptyResultsPreserveCategoryAndFoodErrorsWithBoundedSql() {
        db.update("INSERT INTO categories (id, name) VALUES (99, 'Empty category'), (100, 'Inactive only')");
        db.update("UPDATE foods SET category_id = 100 WHERE id = 12");
        for (long category : List.of(99L, 100L)) {
            assertTrue(readWithCost(2, () -> foodService.getActiveFoods(category)).isEmpty());
            assertTrue(readWithCost(2, () -> foodService.searchFoods("flan", category)).isEmpty());
        }
        // Existing category with active foods but no search match still returns an empty array.
        assertTrue(readWithCost(2, () -> foodService.searchFoods("no-match", 1L)).isEmpty());
        assertTrue(readWithCost(1, () -> foodService.searchFoods("no-match", null)).isEmpty());
        assertReadError(2, BusinessException.Type.NOT_FOUND, "CATEGORY_NOT_FOUND", () -> foodService.getActiveFoods(999L));
        assertReadError(2, BusinessException.Type.NOT_FOUND, "CATEGORY_NOT_FOUND", () -> foodService.searchFoods("Phở", 999L));
        assertReadError(0, BusinessException.Type.INVALID, "VALIDATION_ERROR", () -> foodService.searchFoods(" ", 999L));
        for (long id : List.of(12L, 999L)) {
            assertReadError(1, BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> foodService.getFoodById(id));
        }
        assertReadError(1, BusinessException.Type.NOT_FOUND, "FOOD_NOT_FOUND", () -> foodService.getAvailableFood(999L));
        assertReadError(1, BusinessException.Type.CONFLICT, "FOOD_UNAVAILABLE", () -> foodService.getAvailableFood(12L));
        assertTrue(readWithCost(0, () -> foodService.findByIds(List.of())).isEmpty());
        assertTrue(readWithCost(0, () -> foodService.findByIds(Set.of())).isEmpty());

        db.update("UPDATE foods SET status = 'INACTIVE'");
        assertTrue(readWithCost(1, () -> foodService.getActiveFoods(null)).isEmpty());
        assertTrue(readWithCost(1, () -> foodService.findByIds(List.of(999L))).isEmpty());
    }

    @Test
    void publicFoodJsonAndErrorsStayUnchanged() throws Exception {
        db.update("UPDATE foods SET description = NULL, image_url = 'https://example.test/pho.png', "
                + "price = 12345.67, stock_quantity = 0 WHERE id = 1");
        http.perform(get("/api/foods")).andExpect(status().isOk())
                .andExpect(content().json(json.writeValueAsString(expectedFoods("status = 'ACTIVE'")), JsonCompareMode.STRICT));
        http.perform(get("/api/foods").param("categoryId", "1")).andExpect(status().isOk())
                .andExpect(content().json(json.writeValueAsString(expectedFoods("category_id = 1 AND status = 'ACTIVE'")), JsonCompareMode.STRICT));
        http.perform(get("/api/foods/1")).andExpect(status().isOk())
                .andExpect(content().json(json.writeValueAsString(expectedFoods("id = 1").getFirst()), JsonCompareMode.STRICT));
        http.perform(get("/api/foods/search").param("q", " PHỞ ").param("categoryId", "1"))
                .andExpect(status().isOk()).andExpect(content().json(json.writeValueAsString(
                        expectedFoods("category_id = 1 AND status = 'ACTIVE' AND name LIKE '%Phở%'")), JsonCompareMode.STRICT));
        http.perform(get("/api/foods/12")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("FOOD_NOT_FOUND"));
        http.perform(get("/api/foods").param("categoryId", "999")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CATEGORY_NOT_FOUND"));
        http.perform(get("/api/foods/search").param("q", "Phở").param("categoryId", "999"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CATEGORY_NOT_FOUND"));
        http.perform(get("/api/foods/search").param("q", " ").param("categoryId", "999"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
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

        // On the 2,018-food menu, verify every projected field and the read cost too.
        var active = expectedFoods("status = 'ACTIVE'");
        assertEquals(617, active.size());
        assertEquals(active, readWithCost(1, () -> foodService.getActiveFoods(null)));
        var categoryFoods = expectedFoods("category_id = 8 AND status = 'ACTIVE'");
        assertEquals(100, categoryFoods.size());
        assertEquals(categoryFoods,
                readWithCost(1, () -> foodService.getActiveFoods(8L)));
        assertEquals(expectedFoods("status = 'ACTIVE' AND (name LIKE '%món%' OR description LIKE '%món%')"),
                readWithCost(1, () -> foodService.searchFoods("MÓN", null)));
        assertEquals(expectedFoods("category_id = 8 AND status = 'ACTIVE' AND (name LIKE '%món%' OR description LIKE '%món%')"),
                readWithCost(1, () -> foodService.searchFoods("món", 8L)));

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

    private List<FoodDto> expectedFoods(String predicate) {
        return db.query("SELECT id, category_id, name, description, price, image_url, stock_quantity, status "
                + "FROM foods WHERE " + predicate + " ORDER BY id", (rs, row) -> new FoodDto(
                        rs.getLong("id"), rs.getLong("category_id"), rs.getString("name"),
                        rs.getString("description"), rs.getBigDecimal("price"), rs.getString("image_url"),
                        rs.getInt("stock_quantity"), rs.getString("status")));
    }

    private <T> T readWithCost(long sqlCount, Supplier<T> read) {
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        T result = read.get();
        assertEquals(sqlCount, statistics.getPrepareStatementCount());
        assertEquals(0, statistics.getEntityLoadCount());
        assertEquals(0, statistics.getCollectionLoadCount());
        return result;
    }

    private void assertReadError(long sqlCount, BusinessException.Type type, String code, Supplier<?> read) {
        var error = readWithCost(sqlCount, () -> assertThrows(BusinessException.class, read::get));
        assertEquals(type, error.type());
        assertEquals(code, error.code());
    }

    private String explainTree(String sql) {
        return db.queryForObject("EXPLAIN FORMAT=TREE " + sql, String.class);
    }
}
