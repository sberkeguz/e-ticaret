package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "Gizlenen yorumu içeren özet hiçbir zaman görünmez" kuralı: yorum özette (ya da istekte) kullanıldı, metni gerçek
 * API ile silindi, sonra admin yorumu gizledi. Kural özeti kalıcı olarak da kapatmaz.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewAiHiddenTextTest {
    private static final String CLEAN = "Müşteriler ürünün tazeliğini ve paketlemesini övüyor.";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ReviewAiEventHandler handler;
    @Autowired private ReviewSummaries summaries;
    @Autowired private ReviewModeration moderation;
    @Autowired private ReviewStatsService stats;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;

    private ReviewTestData data;
    private ReviewApiClient api;
    private User admin;
    private long product;
    private long author;
    private long review;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        admin = users.findById(data.user("Yönetici", "Kişi", "ADMIN")).orElseThrow();
        product = data.product();
        for (int i = 0; i < 6; i++) {
            data.review(product, data.user("Yazan", "Kişi"), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED");
        }
        author = data.user("Metni", "Silen");
        data.deliveredOrder(author, product);
        review = data.review(product, author, 1, "Sonradan silinecek yorum metni", "PUBLISHED");
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
        assertEquals(1L, column("content_version"));
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    /** Metin silinmeden önceki isteğin yanıtı gizlemeden sonra gelir; hiç saklanan özet yok. */
    @Test
    void lateSummaryThatUsedTheRemovedTextIsNeverVisibleAfterHide() throws Exception {
        removeText();
        moderation.hide(admin, review, "Uygunsuz");

        handle(1);

        assertFalse(visible());
        handle(column("content_version"));
        assertTrue(visible(), "özet kalıcı kapanmamalı: güncel içeriğin özeti gösterilir");
    }

    @Test
    void storedSummaryThatUsedTheRemovedTextIsHiddenAndANewOneIsDue() throws Exception {
        requested(1);
        handle(1);
        removeText();
        moderation.hide(admin, review, "Uygunsuz");

        assertFalse(visible());
        assertTrue(urgent());
        assertTrue(column("content_version") > column("summary_requested_version"), "yeni istek gidebilmeli");
        handle(column("content_version"));
        assertTrue(visible());
    }

    /** Metin silindikten sonra üretilmiş özet o metni içeremez; kapatılırsa yenisi hiç istenmez, kutu kapalı kalırdı. */
    @Test
    void summaryMadeAfterTheTextWasRemovedStaysVisible() throws Exception {
        handle(1);
        removeText();
        long clean = column("content_version");
        requested(clean);
        handle(clean);

        moderation.hide(admin, review, "Uygunsuz");

        assertTrue(visible());
        assertFalse(urgent(), "istenecek yeni içerik yok");
        handle(1);
        assertTrue(visible());
        assertEquals(clean, jdbc.queryForObject(
                "SELECT source_content_version FROM product_review_summaries WHERE product_id = ?", Long.class, product));
    }

    /** Metin silindikten sonraki istek yoldayken gizlenir: yanıtı temizdir, gösterilir. */
    @Test
    void inFlightCleanRequestIsStillAcceptedAfterHide() throws Exception {
        handle(1);
        removeText();
        long clean = column("content_version");
        requested(clean);

        moderation.hide(admin, review, "Uygunsuz");
        assertFalse(visible());

        handle(clean);
        assertTrue(visible());
    }

    private void removeText() throws Exception {
        api.expect(api.put("/api/reviews/" + review, api.body(1, null, "MASKED"), author), 200);
        assertEquals(2L, column("content_version"));
    }

    private void requested(long version) {
        jdbc.update("UPDATE product_review_stats SET summary_requested_version = ?, summary_urgent = false WHERE product_id = ?",
                version, product); // ReviewSummaryRequester.markRequested gibi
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
}
