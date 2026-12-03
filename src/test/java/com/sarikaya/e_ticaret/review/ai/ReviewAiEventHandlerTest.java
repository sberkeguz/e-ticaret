package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * P13: gelen özet olayının uygulanması ve mağaza özetindeki aiSummary alanı (kriter 55–58, API tarafı).
 * Tekrar gelen mesaj, eski sürüm, filtreye takılan özet, admin gizlemesi ve kalıcı/geçici hata.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewAiEventHandlerTest {
    private static final Instant GENERATED_AT = Instant.parse("2026-11-28T09:30:00Z");
    private static final String CLEAN = "Müşteriler ürünün tazeliğini ve paketlemesini övüyor.";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReviewAiEventHandler handler;
    @Autowired private ReviewModeration moderation;
    @Autowired private ReviewStatsService stats;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private MeterRegistry meters;
    @Autowired private MockMvc mvc;

    private final JsonMapper json = JsonMapper.builder().build();
    private ReviewTestData data;
    private long product;
    private final List<Long> reviewIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
        for (int i = 0; i < 5; i++) {
            reviewIds.add(data.review(product, data.user("Yazan", "Kişi"), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED"));
        }
        recompute(); // içerik sürümü 1
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
        reviewIds.clear();
    }

    @Test
    void generatedSummaryIsStoredAndShownInStoreSummary() throws Exception {
        handler.handle(generated(UUID.randomUUID().toString(), 1, CLEAN, 5));

        JsonNode ai = summary().get("aiSummary");
        assertEquals(CLEAN, ai.get("text").asString());
        assertEquals(5, ai.get("basedOnReviewCount").asInt());
        assertEquals(GENERATED_AT, Instant.parse(ai.get("generatedAt").asString()));
        assertEquals(1L, column("summary_answered_version"));
    }

    @Test
    void noSummaryMeansNoBox() throws Exception {
        assertTrue(summary().get("aiSummary").isNull()); // kriter 55
    }

    @Test
    void fewerThanFivePublishedTextReviewsHidesTheBox() throws Exception {
        handler.handle(generated(UUID.randomUUID().toString(), 1, CLEAN, 5));
        // Bir metinli yorum yayından kalkınca 4 kalır: kutu gösterilmez (kriter 56).
        jdbc.update("UPDATE product_reviews SET status = 'DELETED', deleted_at = now() WHERE id = ?", reviewIds.getFirst());
        recompute();

        assertTrue(summary().get("aiSummary").isNull());
    }

    @Test
    void duplicateMessageIsSkipped() throws Exception {
        String messageId = UUID.randomUUID().toString();
        handler.handle(generated(messageId, 1, CLEAN, 5));
        handler.handle(generated(messageId, 1, "Başka bir özet metni, tekrar gelen mesajdan.", 5));

        assertEquals(CLEAN, summary().get("aiSummary").get("text").asString());
    }

    @Test
    void olderSourceVersionIsSkipped() throws Exception {
        jdbc.update("UPDATE product_reviews SET body = 'Değişen yorum metni burada' WHERE id = ?", reviewIds.getFirst());
        recompute(); // içerik sürümü 2
        handler.handle(generated(UUID.randomUUID().toString(), 2, CLEAN, 5));
        handler.handle(generated(UUID.randomUUID().toString(), 1, "Eski içerikten üretilmiş, geç gelen özet.", 5));

        assertEquals(CLEAN, summary().get("aiSummary").get("text").asString());
        assertEquals(2L, jdbc.queryForObject(
                "SELECT source_content_version FROM product_review_summaries WHERE product_id = ?", Long.class, product));
    }

    @Test
    void summaryCaughtByContentFilterIsStoredButNotShown() throws Exception {
        double before = suppressedCount();
        handler.handle(generated(UUID.randomUUID().toString(), 1, "Daha fazlası için www.ornek-site.com adresine bakın.", 5));

        assertTrue(summary().get("aiSummary").isNull());
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT suppressed FROM product_review_summaries WHERE product_id = ?", Boolean.class, product));
        assertEquals(before + 1, suppressedCount());
    }

    @Test
    void unknownProductIsDeadLettered() {
        long missing = product + 1_000_000;
        ReviewAiEventException e = assertThrows(ReviewAiEventException.class, () -> handler.handle(
                new ReviewSummaryGenerated(UUID.randomUUID().toString(), Instant.now(), null, UUID.randomUUID(),
                        missing, 1, CLEAN, 5, "m-1", GENERATED_AT)));
        assertFalse(e.retryable());
    }

    @Test
    void versionTheBackendNeverHadIsDeadLettered() {
        String messageId = UUID.randomUUID().toString();
        ReviewAiEventException e = assertThrows(ReviewAiEventException.class,
                () -> handler.handle(generated(messageId, 99, CLEAN, 5)));
        assertFalse(e.retryable());
        // İşlem geri alındı: mesaj işlenmiş sayılmaz, özet yazılmaz.
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM processed_messages WHERE message_id = ?",
                Integer.class, messageId));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM product_review_summaries WHERE product_id = ?",
                Integer.class, product));
    }

    @Test
    void adminHidingATextReviewHidesTheSummaryAndRequestsANewOneNow() throws Exception {
        handler.handle(generated(UUID.randomUUID().toString(), 1, CLEAN, 5));
        data.review(product, data.user("Altıncı", "Yazan"), 4, "Altıncı yorum, yine güzel.", "PUBLISHED");
        recompute(); // sürüm 2, 6 metinli yorum

        moderation.hide(admin(), reviewIds.getFirst(), "Uygunsuz içerik");

        assertTrue(summary().get("aiSummary").isNull(), "gizlenen yorumu içerebilecek özet hemen kapanmalı");
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT summary_urgent FROM product_review_stats WHERE product_id = ?", Boolean.class, product));
        long current = column("content_version");
        assertEquals(current, column("summary_min_version"));

        // Gizlemeden önce istenmiş (eski içerikli) özet geç gelirse kabul edilmez.
        handler.handle(generated(UUID.randomUUID().toString(), 2, "Gizlenen yorumu da içeren eski özet.", 5));
        assertTrue(summary().get("aiSummary").isNull());

        // Yeni içerikten üretilen özet gösterilir.
        handler.handle(generated(UUID.randomUUID().toString(), current, CLEAN, 5));
        assertEquals(CLEAN, summary().get("aiSummary").get("text").asString());
    }

    @Test
    void hidingATextlessReviewDoesNotHideTheSummary() throws Exception {
        handler.handle(generated(UUID.randomUUID().toString(), 1, CLEAN, 5));
        long textless = data.review(product, data.user("Metinsiz", "Yazan"), 3, null, "PUBLISHED");
        recompute();

        moderation.hide(admin(), textless, "Deneme");

        assertEquals(CLEAN, summary().get("aiSummary").get("text").asString());
    }

    @Test
    void permanentFailureForTheCurrentRequestStopsResending() {
        UUID requestId = UUID.randomUUID();
        markRequested(requestId, 1);

        handler.handle(failed(requestId, 1, "INVALID_REQUEST", false));

        assertEquals(1L, column("summary_answered_version"));
    }

    @Test
    void retryableFailureLeavesTheRequestOpenForResending() {
        UUID requestId = UUID.randomUUID();
        markRequested(requestId, 1);

        handler.handle(failed(requestId, 1, "MODEL_UNAVAILABLE", true));

        assertEquals(0L, column("summary_answered_version"));
    }

    @Test
    void failureOfAnOlderRequestIsIgnored() {
        markRequested(UUID.randomUUID(), 1);

        handler.handle(failed(UUID.randomUUID(), 1, "INVALID_REQUEST", false));

        assertEquals(0L, column("summary_answered_version"));
    }

    // ------------------------------------------------------------------ yardımcılar

    private ReviewSummaryGenerated generated(String messageId, long version, String summary, int basedOn) {
        return new ReviewSummaryGenerated(messageId, Instant.now(), null, data.sentRequest(product, version), product, version,
                summary, basedOn, "tr-summarizer-2026.11.3", GENERATED_AT);
    }

    private ReviewSummaryFailed failed(UUID requestId, long version, String errorCode, boolean retryable) {
        return new ReviewSummaryFailed(UUID.randomUUID().toString(), Instant.now(), null, requestId, product, version,
                errorCode, retryable, null);
    }

    private void markRequested(UUID requestId, long version) {
        jdbc.update("""
                UPDATE product_review_stats SET summary_requested_version = ?, summary_request_id = ?,
                       summary_requested_at = now(), summary_request_expires_at = now() + interval '6 hours'
                 WHERE product_id = ?""", version, requestId, product);
    }

    private com.sarikaya.e_ticaret.user.entity.User admin() {
        return users.findById(data.user("Yönetici", "Kişi", "ADMIN")).orElseThrow();
    }

    private long column(String name) {
        return jdbc.queryForObject("SELECT " + name + " FROM product_review_stats WHERE product_id = ?", Long.class, product);
    }

    private double suppressedCount() {
        var counter = meters.find("review_ai.summary.suppressed").counter();
        return counter == null ? 0 : counter.count();
    }

    private void recompute() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
    }

    private JsonNode summary() throws Exception {
        var response = mvc.perform(get("/api/products/" + product + "/reviews/summary")).andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString());
        return json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }
}
