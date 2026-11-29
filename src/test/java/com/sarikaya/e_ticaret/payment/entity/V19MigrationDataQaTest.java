package com.sarikaya.e_ticaret.payment.entity;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * QA 2. tur: V19 (last_event_attempt_id) mevcut verili tabloda. Ayrı, geçici bir PostgreSQL açılır;
 * migration'lar V18'e kadar uygulanır, eski sürümün yazabileceği satırlar eklenir, sonra V19.
 * Satırlar: sıra dolu + deneme dolu, sıra boş + deneme dolu, sıra dolu + deneme boş (IyzicoService
 * öncesi eski ödeme), ikisi de boş.
 */
class V19MigrationDataQaTest {
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @BeforeAll
    static void start() {
        POSTGRES.start();
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    private Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .outOfOrder(true)
                .target(target)
                .load();
    }

    @Test
    void existingRowsGetOwnerOnlyWhenSequenceAndAttemptArePresent() throws Exception {
        flyway("18").migrate();
        UUID withSeq = UUID.randomUUID();
        UUID withoutSeq = UUID.randomUUID();
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement()) {
            // Yabancı anahtarlar (orders/users) bu veri senaryosu için devre dışı.
            s.execute("SET session_replication_role = replica");
            s.execute("INSERT INTO payments (order_id, token, attempt_id, last_event_sequence, status, created_at, reservation_started_at) VALUES "
                    + "(1, 'iyz-1', '" + withSeq + "', 41, 'PAID', now(), now()),"
                    + "(2, 'iyz-2', '" + withoutSeq + "', NULL, 'PENDING', now(), now()),"
                    + "(3, 'legacy-3', NULL, 7, 'PAID', now(), now()),"
                    + "(4, NULL, NULL, NULL, 'EXPIRED', now(), now())");
        }

        flyway("19").migrate();

        Map<Long, Object[]> rows = new HashMap<>();
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT order_id, last_event_sequence, last_event_attempt_id FROM payments")) {
            while (rs.next()) {
                rows.put(rs.getLong(1), new Object[]{rs.getObject(2), rs.getObject(3)});
            }
        }
        assertEquals(4, rows.size());
        assertEquals(41L, rows.get(1L)[0]);
        assertEquals(withSeq, rows.get(1L)[1], "sıra kaydın güncel denemesine ait sayılır");
        assertNull(rows.get(2L)[1], "sıra yoksa sahip de yok");
        assertEquals(7L, rows.get(3L)[0]);
        assertNull(rows.get(3L)[1], "denemesi olmayan eski ödemede sahip boş kalır");
        assertNull(rows.get(4L)[0]);
        assertNull(rows.get(4L)[1]);

        // Sütun türü Payment.lastEventAttemptId (UUID) ile uyumlu.
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT data_type, is_nullable FROM information_schema.columns "
                     + "WHERE table_name = 'payments' AND column_name = 'last_event_attempt_id'")) {
            rs.next();
            assertEquals("uuid", rs.getString(1));
            assertEquals("YES", rs.getString(2));
        }
    }
}
