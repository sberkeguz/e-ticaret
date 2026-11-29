package com.sarikaya.e_ticaret.payment.entity;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA (3. tur): üretim veritabanının gerçek durumu. V21 (kargo) commit'li ve çalışmış; V19 ve V20 bu işle
 * sonradan geliyor. Ayrı geçici PostgreSQL: önce V19/V20 hariç tüm migration'lar (V1..V18 + V21),
 * eski sürümün yazabileceği satırlar (PAID, PENDING, REVIEW, REFUNDED; last_event_sequence dolu/boş,
 * açık eski uyarı, kargo gönderisi), sonra uygulamanın ayarıyla (out-of-order=true) tam migrate.
 */
class V19V20AfterV21MigrationQaTest {
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @BeforeAll
    static void start() {
        POSTGRES.start();
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    private static Flyway flyway(String location, boolean outOfOrder) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(location)
                .outOfOrder(outOfOrder)
                .cleanDisabled(false)
                .load();
    }

    /**
     * classpath:db/migration'ın V19/V20 olmadan kopyası (üretimde çalışmış olan küme). V22 de bu işle gelir
     * (V20'nin tablosunu değiştirir), üretimde çalışmadı; o da hariç tutulur.
     */
    private static Path withoutV19V20() throws IOException, URISyntaxException {
        URL v1 = V19V20AfterV21MigrationQaTest.class.getResource("/db/migration/V1__admin_user.sql");
        Path source = Paths.get(v1.toURI()).getParent();
        Path target = Files.createTempDirectory("qa-migrations-");
        try (Stream<Path> files = Files.list(source)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith("V19__") && !name.startsWith("V20__") && !name.startsWith("V22__")) {
                    try (InputStream in = Files.newInputStream(file)) {
                        Files.copy(in, target.resolve(name));
                    }
                }
            }
        }
        return target;
    }

    @Test
    void v19AndV20RunAfterV21OnARealisticDatabaseAndSeedRowsCorrectly() throws Exception {
        flyway("classpath:db/migration", false).clean();
        flyway("filesystem:" + withoutV19V20(), false).migrate();

        UUID paid = UUID.randomUUID();
        UUID pendingWithSeq = UUID.randomUUID();
        UUID pendingNoSeq = UUID.randomUUID();
        UUID review = UUID.randomUUID();
        UUID refunded = UUID.randomUUID();
        UUID alertAttempt = UUID.randomUUID();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");   // orders/users yabancı anahtarları bu senaryoda yok
            s.execute("INSERT INTO payments (order_id, token, attempt_id, last_event_sequence, status, created_at,"
                    + " reservation_started_at, last_attempt_status) VALUES "
                    + "(101, 'iyz-101', '" + paid + "', 41, 'PAID', now(), now(), NULL),"
                    + "(102, NULL, '" + pendingWithSeq + "', 52, 'PENDING', now(), now(), 'FAILED'),"
                    + "(103, NULL, '" + pendingNoSeq + "', NULL, 'PENDING', now(), now(), NULL),"
                    + "(104, 'iyz-104', '" + review + "', 63, 'REVIEW', now(), now(), NULL),"
                    + "(105, 'iyz-105', '" + refunded + "', NULL, 'REFUNDED', now(), now(), NULL),"
                    + "(106, 'LOCAL-eski', NULL, NULL, 'PAID', now(), now(), NULL)");
            s.execute("INSERT INTO payment_alerts (kind, order_id, attempt_id, iyzico_payment_id, amount, refunded, message)"
                    + " VALUES ('SECOND_PAYMENT', 101, '" + alertAttempt + "', 'iyz-x', 10.00, false, 'eski uyarı')");
            s.execute("INSERT INTO order_shipments (order_id, request_no, status, status_at) VALUES (101, 1, 'IN_TRANSIT', now())");
        }

        // Uygulama ayarı olmadan (out-of-order=false) V19/V20 V21'in gerisinde kalır; ayar şart.
        assertThrows(FlywayException.class, () -> flyway("classpath:db/migration", false).migrate());
        var result = flyway("classpath:db/migration", true).migrate();
        assertEquals(3, result.migrationsExecuted, "yalnız V19, V20 ve V22 çalışmalı");
        for (MigrationInfo info : flyway("classpath:db/migration", true).info().all()) {
            assertTrue(info.getState().isApplied(), info.getVersion() + " " + info.getState());
        }
        flyway("classpath:db/migration", true).validate();

        Map<Long, Map<String, Object>> rows = new HashMap<>();
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT order_id, attempt_id, started_attempt_id, last_event_attempt_id,"
                     + " last_event_sequence FROM payments")) {
            while (r.next()) {
                Map<String, Object> row = new HashMap<>();
                row.put("attempt", r.getObject("attempt_id"));
                row.put("started", r.getObject("started_attempt_id"));
                row.put("owner", r.getObject("last_event_attempt_id"));
                row.put("seq", r.getObject("last_event_sequence"));
                rows.put(r.getLong("order_id"), row);
            }
        }
        // started_attempt_id = attempt_id (her satır); last_event_attempt_id yalnız sıra doluysa.
        assertEquals(paid, rows.get(101L).get("started"));
        assertEquals(paid, rows.get(101L).get("owner"));
        assertEquals(pendingWithSeq, rows.get(102L).get("owner"));
        assertNull(rows.get(103L).get("owner"));
        assertEquals(review, rows.get(104L).get("owner"));
        assertNull(rows.get(105L).get("owner"));
        assertNull(rows.get(106L).get("started"));
        assertNull(rows.get(106L).get("owner"));

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertEquals(0, count(s, "SELECT count(*) FROM payment_attempt_outcomes"),
                    "V20 satır tohumlamaz; ilk olayda/kodda tohumlanır");
            assertEquals(1, count(s, "SELECT count(*) FROM payment_alerts WHERE NOT auto_resolved AND resolved_at IS NULL"),
                    "eski açık uyarı açık kalmalı, auto_resolved=false");
            assertEquals(1, count(s, "SELECT count(*) FROM order_shipments"), "V21 verisi korunmalı");
            // Yeni tablo kısıtları: bilinmeyen durum ve ait olmayan ödeme reddedilir.
            s.execute("SET session_replication_role = origin");
            assertThrows(SQLException.class, () -> s.execute("INSERT INTO payment_attempt_outcomes (attempt_id, payment_id,"
                    + " order_id, status, updated_at) VALUES ('" + UUID.randomUUID() + "', 999999, 1, 'SUCCEEDED', now())"));
        }
        try (Connection c = connect(); Statement s = c.createStatement()) {
            Long paymentId = longValue(s, "SELECT id FROM payments WHERE order_id = 101");
            assertThrows(SQLException.class, () -> s.execute("INSERT INTO payment_attempt_outcomes (attempt_id, payment_id,"
                    + " order_id, status, updated_at) VALUES ('" + UUID.randomUUID() + "', " + paymentId + ", 101, 'REFUNDED', now())"),
                    "REFUNDED tabloda tutulmaz (CHECK)");
        }
        List<String> history = new ArrayList<>();
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank")) {
            while (r.next()) {
                history.add(r.getString(1));
            }
        }
        int v21 = history.indexOf("21");
        assertTrue(v21 >= 0 && history.indexOf("19") > v21 && history.indexOf("20") > v21,
                "V19/V20 V21'den sonra kurulmuş olmalı: " + history);
        assertTrue(history.indexOf("22") > history.indexOf("20"), "V22 V20'den sonra kurulmuş olmalı: " + history);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static long count(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    private static Long longValue(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }
}
