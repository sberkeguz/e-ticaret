package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewApiClient.Response;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * QA: yorum satırı üzerinde yarışan işlemler (kullanıcı düzenleme/silme, admin gizle/geri al/yayımla, oy).
 * <p>
 * Zamanlama deterministik: test, ürünün product_review_stats satırını kendi bağlantısında FOR UPDATE ile tutar.
 * İstekler sırayla başlatılır; her biri yorumu (kilitsiz) okuduktan sonra lockStats'ta bekler. Bekleyenler
 * pg_stat_activity'den sayılır, sonra kilit bırakılır ve PostgreSQL bekleyenleri geliş sırasıyla çalıştırır.
 * Bu, iki isteğin üretimde aynı ürüne art arda gelmesiyle birebir aynı sıralamadır.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewRaceQaTest {
    private static final String CLEAN_TEXT = "Ürün beklediğim gibi değildi, biraz küçük geldi.";
    private static final String EDITED_TEXT = "Düzenledim: aslında idare eder, iade etmeyeceğim.";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private DataSource dataSource;

    private ReviewTestData data;
    private ReviewApiClient api;
    private ExecutorService pool;
    private Connection statsLock;
    private long product;
    private long buyer;
    private long admin;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        pool = Executors.newFixedThreadPool(3);
        product = data.product();
        buyer = data.user("Berke", "Güz");
        data.deliveredOrder(buyer, product);
        admin = data.user("Ada", "Yönetici", "ADMIN");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (statsLock != null) {
            statsLock.rollback();
            statsLock.close();
        }
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
        data.cleanup();
    }

    /**
     * QA-HATA: Kullanıcı düzenlemesi admin gizlemesiyle yarışınca gizleme geri alınıyor. Admin gizler (200), hemen
     * ardından işlenen düzenleme eski "PUBLISHED" durumunu gördüğü için REVIEW_HIDDEN_BY_ADMIN yerine 200 alır ve
     * yorum yeniden yayına çıkar.
     */
    @Test
    void editRacingAdminHideMustNotRepublishTheHiddenReview() throws Exception {
        long review = createReview(2, CLEAN_TEXT);
        holdStatsLock();

        Future<Response> hide = start(() -> api.post(actionUrl(review, "hide"), "{\"note\":\"Uygunsuz.\"}", admin), 1);
        Future<Response> edit = start(() -> api.put("/api/reviews/" + review,
                api.body(5, EDITED_TEXT, "MASKED"), buyer), 2);
        releaseStatsLock();

        assertEquals(200, hide.get(30, TimeUnit.SECONDS).status());
        Response edited = edit.get(30, TimeUnit.SECONDS);
        assertEquals("HIDDEN", status(review), "admin gizledi, düzenleme yorumu yeniden yayına çıkarmamalı");
        assertEquals(409, edited.status(), edited.raw());
        assertEquals("REVIEW_HIDDEN_BY_ADMIN", edited.code());
        assertEquals(0, ratingCount());
    }

    /**
     * QA-HATA: Kullanıcı kendi yorumunu siler (204), aynı anda bekleyen admin "geri al" eski HIDDEN durumunu gördüğü
     * için 409 yerine 200 döner ve silinen yorumu yeniden yayına çıkarır.
     */
    @Test
    void adminRestoreRacingOwnerDeleteMustNotResurrectTheDeletedReview() throws Exception {
        long review = createReview(1, CLEAN_TEXT);
        api.expect(api.post(actionUrl(review, "hide"), "{\"note\":\"Kontrol.\"}", admin), 200);
        holdStatsLock();

        Future<Response> delete = start(() -> api.delete("/api/reviews/" + review, buyer), 1);
        Future<Response> restore = start(() -> api.post(actionUrl(review, "restore"), "", admin), 2);
        releaseStatsLock();

        assertEquals(204, delete.get(30, TimeUnit.SECONDS).status());
        Response restored = restore.get(30, TimeUnit.SECONDS);
        assertEquals("DELETED", status(review), "kullanıcının sildiği yorum geri gelmemeli");
        assertEquals(409, restored.status(), restored.raw());
        assertEquals("INVALID_TRANSITION", restored.code());
        assertEquals(0, ratingCount());
    }

    /**
     * QA-HATA (veri kaybı): İncelemedeki yorumu kullanıcı düzenler (200), hemen ardından işlenen admin "yayımla"
     * eski satırı (eski metin ve puan) veritabanına geri yazar. Kullanıcının yeni metni hiçbir yerde kalmaz:
     * revizyon tablosunda yalnızca eski metin vardır.
     */
    @Test
    void adminPublishRacingOwnerEditMustNotLoseTheEditedText() throws Exception {
        long review = createReview(2, "Daha ucuzu www.ornek-dukkan.com adresinde var.");
        assertEquals("IN_REVIEW", status(review));
        String newText = "Yeni metnim: www.baska-dukkan.com daha ucuz satıyor.";
        holdStatsLock();

        Future<Response> edit = start(() -> api.put("/api/reviews/" + review, api.body(4, newText, "MASKED"), buyer), 1);
        String body = data.publishBody(review);
        Future<Response> publish = start(() -> api.post(actionUrl(review, "publish"), body, admin), 2);
        releaseStatsLock();

        assertEquals(200, edit.get(30, TimeUnit.SECONDS).status());
        Response published = publish.get(30, TimeUnit.SECONDS);
        int copies = jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM product_reviews WHERE id = ? AND body = ?)
                     + (SELECT count(*) FROM product_review_revisions WHERE review_id = ? AND body = ?)""",
                Integer.class, review, newText, review, newText);
        assertTrue(copies > 0, "kullanıcının düzenlediği metin kayboldu (yayımla yanıtı: " + published.raw() + ")");
        assertEquals(newText, jdbc.queryForObject("SELECT body FROM product_reviews WHERE id = ?", String.class, review));
        assertEquals(4, jdbc.queryForObject("SELECT rating FROM product_reviews WHERE id = ?", Integer.class, review));
    }

    /**
     * QA-HATA: Admin gizlemesi lockStats'ta beklerken verilen oy (200, helpfulCount 1) gizleme kaydedilince
     * siliniyor: helpful_count 0'a döner, review_votes'ta oy durur. Geri alınca oy geri gelmez (kriter 32).
     */
    @Test
    void voteGivenWhileAdminHideWaitsIsKeptAfterRestore() throws Exception {
        long review = createReview(5, CLEAN_TEXT);
        long voter = data.user("Oy", "Veren");
        holdStatsLock();

        Future<Response> hide = start(() -> api.post(actionUrl(review, "hide"), "{\"note\":\"Kontrol.\"}", admin), 1);
        Response vote = api.put("/api/reviews/" + review + "/vote", null, voter);
        assertEquals(200, vote.status(), vote.raw());
        assertEquals(1, vote.body().get("helpfulCount").asInt());
        releaseStatsLock();
        assertEquals(200, hide.get(30, TimeUnit.SECONDS).status());

        api.expect(api.post(actionUrl(review, "restore"), "", admin), 200);

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_votes WHERE review_id = ?", Integer.class, review));
        assertEquals(1, jdbc.queryForObject("SELECT helpful_count FROM product_reviews WHERE id = ?", Integer.class, review),
                "helpful_count review_votes ile tutarlı olmalı");
        Response list = api.get("/api/products/" + product + "/reviews", null);
        assertEquals(1, api.expect(list, 200).get("items").get(0).get("helpfulCount").asInt());
    }

    /**
     * QA-HATA (düşük): İki admin aynı yorumu aynı anda gizleyince ikisi de 200 alır ve iki audit kaydı yazılır;
     * ikincisinin 409 INVALID_TRANSITION alması beklenir. İlk gizleme notu sessizce ezilir.
     */
    @Test
    void twoAdminsHidingAtOnceGiveOneSuccessAndOneConflict() throws Exception {
        long review = createReview(3, CLEAN_TEXT);
        long admin2 = data.user("İkinci", "Yönetici", "ADMIN");
        holdStatsLock();

        Future<Response> first = start(() -> api.post(actionUrl(review, "hide"), "{\"note\":\"Birinci not.\"}", admin), 1);
        Future<Response> second = start(() -> api.post(actionUrl(review, "hide"), "{\"note\":\"İkinci not.\"}", admin2), 2);
        releaseStatsLock();

        List<Integer> statuses = new ArrayList<>(List.of(first.get(30, TimeUnit.SECONDS).status(),
                second.get(30, TimeUnit.SECONDS).status()));
        statuses.sort(null);
        assertEquals(List.of(200, 409), statuses);
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM admin_audit_log
                 WHERE target_type = 'PRODUCT_REVIEW' AND target_id = ? AND action = 'REVIEW_HIDE'""",
                Integer.class, String.valueOf(review)));
    }

    // ---- yardımcılar ----

    private long createReview(int rating, String text) throws Exception {
        Response created = api.post("/api/products/" + product + "/reviews", api.body(rating, text, "MASKED"), buyer);
        return api.expect(created, 201).get("id").asLong();
    }

    private void holdStatsLock() throws Exception {
        statsLock = dataSource.getConnection();
        statsLock.setAutoCommit(false);
        try (PreparedStatement ps = statsLock.prepareStatement(
                "SELECT product_id FROM product_review_stats WHERE product_id = ? FOR UPDATE")) {
            ps.setLong(1, product);
            ps.executeQuery().close();
        }
    }

    private void releaseStatsLock() throws Exception {
        statsLock.commit();
        statsLock.close();
        statsLock = null;
    }

    /** İsteği başlatır ve lockStats'ta bekleyen istek sayısı {@code waiters}'a ulaşana kadar bekler. */
    private Future<Response> start(Callable<Response> call, int waiters) throws Exception {
        Future<Response> future = pool.submit(call);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (true) {
            Integer waiting = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                     WHERE wait_event_type = 'Lock' AND query LIKE '%product_review_stats%FOR UPDATE%'""",
                    Integer.class);
            if (waiting != null && waiting >= waiters) {
                return future;
            }
            if (future.isDone()) {
                fail("istek kilitte beklemeden bitti: " + future.get().raw());
            }
            if (System.nanoTime() > deadline) {
                fail("istek lockStats'a ulaşmadı");
            }
            Thread.sleep(20);
        }
    }

    private String status(long review) {
        return jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, review);
    }

    private int ratingCount() {
        return jdbc.queryForObject("SELECT rating_count FROM product_review_stats WHERE product_id = ?",
                Integer.class, product);
    }

    private static String actionUrl(long review, String action) {
        return "/api/admin/reviews/" + review + "/" + action;
    }
}
