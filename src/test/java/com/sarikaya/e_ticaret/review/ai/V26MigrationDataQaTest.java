package com.sarikaya.e_ticaret.review.ai;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** QA, P13: V26, V1–V25'i çalışmış ve dolu bir veritabanına kayıpsız uygulanır. */
class V26MigrationDataQaTest {
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @BeforeAll
    static void start() {
        POSTGRES.start();
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    @Test
    void v26KeepsEveryExistingRowOfAPopulatedV25Database() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        flyway("25").migrate();
        assertEquals("25", flyway("25").info().current().getVersion().getVersion());

        long user = jdbc.queryForObject("""
                INSERT INTO users (username, password, role, is_active, first_name, last_name)
                VALUES ('v26', 'x', 'USER', true, 'A', 'B') RETURNING id""", Long.class);
        long product = jdbc.queryForObject("""
                INSERT INTO products (name, price, stock, active) VALUES ('v26', 10, 5, true) RETURNING id""", Long.class);
        jdbc.update("""
                INSERT INTO product_reviews (product_id, user_id, rating, body, display_name, display_name_mode, status)
                VALUES (?, ?, 5, 'Göç öncesi yorum metni', 'A**** B**', 'MASKED', 'PUBLISHED')""", product, user);
        jdbc.update("""
                INSERT INTO product_review_stats (product_id, rating_count, rating_sum, text_count, count_5,
                                                  content_version, content_fingerprint)
                VALUES (?, 1, 5, 1, 1, 7, md5('x'))""", product);
        long order = jdbc.queryForObject("""
                INSERT INTO orders (user_id, first_name, last_name, phone, city, district, neighborhood, address,
                                    total, status, created_at)
                VALUES (?, 'T', 'A', '05550000000', 'İstanbul', 'Kadıköy', 'Moda', 'adres', 10, 'DELIVERED', now())
                RETURNING id""", Long.class, user);
        jdbc.update("INSERT INTO order_items (order_id, product_id, product_name, price, quantity) VALUES (?, ?, 'v26', 10, 1)",
                order, product);

        Map<String, String> columns = new LinkedHashMap<>();
        for (String table : jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                 WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
                   AND table_name <> 'flyway_schema_history' ORDER BY 1""", String.class)) {
            columns.put(table, jdbc.queryForObject("""
                    SELECT string_agg(quote_ident(column_name), ',' ORDER BY ordinal_position)
                      FROM information_schema.columns
                     WHERE table_schema = 'public' AND table_name = ?""", String.class, table));
        }
        Map<String, List<String>> before = dump(jdbc, columns);
        for (String table : List.of("product_reviews", "product_review_stats", "orders", "order_items")) {
            assertFalse(before.get(table).isEmpty(), table);
        }

        assertEquals(1, flyway("26").migrate().migrationsExecuted);

        assertEquals(before, dump(jdbc, columns));
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM product_review_stats WHERE product_id = ?", product);
        assertEquals(0L, row.get("summary_answered_version"));
        assertEquals(0L, row.get("summary_min_version"));
        assertEquals(false, row.get("summary_urgent"));
        assertNull(row.get("summary_request_id"));
        assertEquals(1, flyway("27").migrate().migrationsExecuted, "V27");
        assertEquals(before, dump(jdbc, columns), "V27 eski veriyi değiştirmez");
        assertNull(jdbc.queryForMap("SELECT * FROM product_review_stats WHERE product_id = ?", product)
                .get("summary_pending_request_id"));
        assertEquals(0, flyway("27").migrate().migrationsExecuted);
    }

    private static Map<String, List<String>> dump(JdbcTemplate jdbc, Map<String, String> columns) {
        Map<String, List<String>> rows = new LinkedHashMap<>();
        columns.forEach((table, cols) -> rows.put(table, jdbc.queryForList(
                "SELECT row_to_json(x)::text AS j FROM (SELECT " + cols + " FROM " + table + ") x ORDER BY 1", String.class)));
        return rows;
    }

    private static Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").target(target).load();
    }
}
