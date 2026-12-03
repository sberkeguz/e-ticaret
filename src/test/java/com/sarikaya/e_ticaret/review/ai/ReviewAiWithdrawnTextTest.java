package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.entity.RejectReason;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * KVKK: sahibinin geri çektiği metni içerebilecek özet görünür kalmaz. Gerçek API ile silme, metni kaldırma ve
 * incelemeye düşen düzenleme; sıradan düzenleme ve hiç yayınlanmamış yorum özeti kapatmaz. Kullanıcı işlemlerinin
 * acil isteği ürün başına 5 dakikada bir istekle sınırlıdır.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewAiWithdrawnTextTest {
    private static final String CLEAN = "Müşteriler ürünün tazeliğini ve paketlemesini övüyor.";
    private static final String BAD = "bakın www.ornek.com adresine gidin";

    enum Withdrawal { DELETE, REMOVE_TEXT, MOVE_TO_REVIEW }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private ReviewAiEventHandler handler;
    @Autowired private ReviewSummaries summaries;
    @Autowired private ReviewSummaryRequester requester;
    @Autowired private ReviewModeration moderation;
    @Autowired private ReviewStatsService stats;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;

    private final JsonMapper json = JsonMapper.builder().build();
    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;
    private long author;
    private long review;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
        for (int i = 0; i < 6; i++) {
            data.review(product, data.user("Yazan", "Kişi"), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED");
        }
        author = data.user("Metni", "Çeken");
        data.deliveredOrder(author, product);
        review = data.review(product, author, 1, "Sonradan geri çekilecek metin", "PUBLISHED");
        recompute();
        requested(1);
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    @ParameterizedTest
    @EnumSource(Withdrawal.class)
    void storedSummaryIsClosedAndANewOneIsDueAtOnce(Withdrawal how) throws Exception {
        handle(1);
        assertTrue(visible());

        withdraw(how);

        assertFalse(visible());
        assertTrue(urgent());
        handle(1);
        assertFalse(visible(), "geç gelen eski yanıt");
        handle(column("content_version"));
        assertTrue(visible());
    }

    @ParameterizedTest
    @EnumSource(Withdrawal.class)
    void lateAnswerOfAnOlderVersionIsRejected(Withdrawal how) throws Exception {
        withdraw(how);

        handle(1);

        assertFalse(visible());
    }

    /** İncelemeye düşen düzenlemeden sonra admin reddi ya da silme: ikinci kez kapatacak bir şey yok. */
    @Test
    void laterStepsOfAnAlreadyWithdrawnReviewKeepTheCurrentSummaryOpen() throws Exception {
        withdraw(Withdrawal.MOVE_TO_REVIEW);
        handle(column("content_version"));
        User admin = users.findById(data.user("Yönetici", "Kişi", "ADMIN")).orElseThrow();

        moderation.reject(admin, review, RejectReason.LINK, data.seen(review));
        assertTrue(visible());
        api.expect(api.delete("/api/reviews/" + review, author), 204);
        assertTrue(visible());
    }

    @Test
    void ordinaryEditKeepsTheSummaryAndTheDebounce() throws Exception {
        handle(1);

        put("Yine yayında kalan başka bir metin");

        assertEquals(2, column("content_version"));
        assertTrue(visible());
        assertFalse(urgent());
        assertEquals(0, column("summary_min_version"));
    }

    /** Metin A (özette) → metin B (özet açık kalır) → silme: A'yı içeren özet de kapanır. */
    @Test
    void deletingAfterAnOrdinaryEditClosesTheSummaryOfTheFirstText() throws Exception {
        handle(1);
        put("Yine yayında kalan başka bir metin");

        withdraw(Withdrawal.DELETE);

        assertFalse(visible());
    }

    @Test
    void neverPublishedReviewClosesNothing() throws Exception {
        handle(1);
        long other = data.user("Hiç", "Yayınlanmadı");
        data.deliveredOrder(other, product);
        long id = api.expect(api.post("/api/products/" + product + "/reviews", api.body(2, BAD, "MASKED"), other), 201)
                .get("id").asLong();
        api.expect(api.put("/api/reviews/" + id, api.body(2, BAD + " tekrar", "MASKED"), other), 200);
        // Başka bir yorumun sıradan düzenlemesi özeti eskitir; yine de kapanmamalı.
        put("Yine yayında kalan başka bir metin");
        api.expect(api.delete("/api/reviews/" + id, other), 204);

        assertTrue(visible());
        assertFalse(urgent());
        assertEquals(0, column("summary_min_version"));
    }

    @Test
    void textlessReviewClosesNothing() throws Exception {
        long other = data.user("Metinsiz", "Yazan");
        long id = data.review(product, other, 4, null, "PUBLISHED");
        recompute();
        handle(1);
        put("Yine yayında kalan başka bir metin"); // özet artık eski sürüm

        api.expect(api.delete("/api/reviews/" + id, other), 204);

        assertTrue(visible());
        assertFalse(urgent());
    }

    /** Silme işlemi geri alınırsa özet de kapanmamış olur (aynı transaction). */
    @Test
    void closingIsPartOfTheSameTransaction() throws Exception {
        handle(1);
        jdbc.execute("ALTER TABLE product_review_stats ADD CONSTRAINT p13_min CHECK (summary_min_version = 0) NOT VALID");
        try {
            api.delete("/api/reviews/" + review, author);
        } catch (Exception expected) {
            // 500 ya da istisna; önemli olan kalıcı durum
        } finally {
            jdbc.execute("ALTER TABLE product_review_stats DROP CONSTRAINT p13_min");
        }

        assertTrue(visible());
        assertEquals("PUBLISHED", jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, review));
        assertEquals(1, column("content_version"));
    }

    /**
     * Kötüye kullanım: metni kaldır/geri yaz döngüsü, her adımda tur çalışsa bile 5 dakikada tek acil istek üretir;
     * son istek 5 dakikadan eskiyse acil istek yeniden gider. Yazma hız sınırı nedeniyle 5 yazma denenir.
     */
    @Test
    void repeatedCyclesOfOneUserAreThrottled() throws Exception {
        drain();
        int sent = 0;
        for (int i = 0; i < 5; i++) {
            put(i % 2 == 0 ? null : "Geri yazılan metin numara " + i);
            requester.requestDue();
            sent += requests();
        }
        assertEquals(1, sent, "5 dakikada en çok bir acil istek");
        assertFalse(visible());

        jdbc.update("UPDATE product_review_stats SET summary_requested_at = now() - interval '6 minutes', summary_pending_at = now() - interval '6 minutes' WHERE product_id = ?", product);
        withdraw(Withdrawal.DELETE); // metin zaten yok: yeni acil istek sebebi değil
        requester.requestDue();
        assertEquals(0, requests());
    }

    @Test
    void urgentAgainAfterFiveMinutes() throws Exception {
        drain();
        put(null);
        requester.requestDue();
        assertEquals(1, requests());
        put("Geri yazılan metin burada");
        jdbc.update("UPDATE product_review_stats SET summary_requested_at = now() - interval '6 minutes', summary_pending_at = now() - interval '6 minutes' WHERE product_id = ?", product);
        put(null);
        requester.requestDue();
        assertEquals(1, requests());
    }

    // ------------------------------------------------------------------ yardımcılar

    private void withdraw(Withdrawal how) throws Exception {
        switch (how) {
            case DELETE -> api.expect(api.delete("/api/reviews/" + review, author), 204);
            case REMOVE_TEXT -> put(null);
            case MOVE_TO_REVIEW -> {
                put(BAD);
                assertEquals("IN_REVIEW", jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, review));
            }
        }
    }

    private void put(String text) throws Exception {
        api.expect(api.put("/api/reviews/" + review, api.body(1, text, "MASKED"), author), 200);
    }

    /** Sürüm 10 dk önce istenmiş (acil istek sınırı dolmuş). */
    private void requested(long version) {
        jdbc.update("""
                UPDATE product_review_stats SET summary_requested_version = ?, summary_answered_version = ?,
                       summary_requested_at = now() - interval '10 minutes' WHERE product_id = ?""", version, version, product);
    }

    private void recompute() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
    }

    private void handle(long version) {
        handler.handle(new ReviewSummaryGenerated(UUID.randomUUID().toString(), Instant.now(), null, data.sentRequest(product, version),
                product, version, CLEAN, 5, "m", Instant.now()));
    }

    private boolean visible() {
        return summaries.visible(product, 6).isPresent();
    }

    private boolean urgent() {
        return jdbc.queryForObject("SELECT summary_urgent FROM product_review_stats WHERE product_id = ?",
                Boolean.class, product);
    }

    private long column(String name) {
        return jdbc.queryForObject("SELECT " + name + " FROM product_review_stats WHERE product_id = ?", Long.class, product);
    }

    private int requests() {
        int count = 0;
        for (Message m; (m = rabbit.receive(ReviewSummaryRequesterTest.REQUESTS_QUEUE, 300)) != null; ) {
            if (json.readTree(m.getBody()).get("data").get("productId").asLong() == product) {
                count++;
            }
        }
        return count;
    }

    private void drain() {
        requests();
    }
}
