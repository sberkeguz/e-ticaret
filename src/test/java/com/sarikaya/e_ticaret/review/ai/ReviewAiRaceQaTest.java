package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** QA, P13: sıra ve yarış saldırıları (geçici PostgreSQL + RabbitMQ). */
@IntegrationTest
class ReviewAiRaceQaTest {
    private static final String REQUESTS_QUEUE = "review-ai.summary-requests";
    private static final String CLEAN = "Müşteriler ürünün tazeliğini ve paketlemesini övüyor.";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate namedJdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private ObjectMapper json;
    @Autowired private ReviewAiEventHandler handler;
    @Autowired private ReviewSummaries summaries;
    @Autowired private ReviewStatsService stats;
    @Autowired private ReviewModeration moderation;
    @Autowired private UserRepository users;

    private ReviewTestData data;
    private long product;
    private User admin;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
        admin = users.findById(data.user("Yönetici", "Kişi", "ADMIN")).orElseThrow();
        drain();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    /**
     * Servis kalıcı hatayı (ör. INVALID_REQUEST) yayın onayı ile işaret (tx2) arasında bildirir: requestId henüz
     * kaydedilmediği için hata eşleşmez. Beklenen: kalıcı hata o sürümü kapatır, istek 6 saatte bir tekrarlanmaz.
     */
    @Test
    void permanentFailureArrivingBeforeTheMarkStillStopsResending() {
        reviews(5);
        RabbitTemplate fast = mock(RabbitTemplate.class);
        when(fast.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            JsonNode command = requestFor(5_000);
            handler.handle(failed(UUID.fromString(command.get("messageId").asString()),
                    command.get("data").get("contentVersion").asLong()));
            return result;
        });

        requester(fast).requestDue();

        assertEquals(1L, column("summary_requested_version"));
        assertEquals(1L, column("summary_answered_version"), "kalıcı hata kaydedilmeli");
    }

    /** Özet işaretten önce gelirse yanıt sayılır; süre dolsa da yeniden istenmez. */
    @Test
    void summaryArrivingBeforeTheMarkIsNotRequestedAgain() {
        reviews(5);
        RabbitTemplate fast = mock(RabbitTemplate.class);
        when(fast.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            handler.handle(generated(UUID.randomUUID().toString(), 1));
            return result;
        });
        requester(fast).requestDue();
        assertNotNull(requestFor(5_000));
        jdbc.update("UPDATE product_review_stats SET summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?", product);

        requester(rabbit).requestDue();

        assertNull(requestFor(500));
    }

    /** Admin, anlık görüntü ile işaret arasında gizler: o isteğin özeti görünmez, acil istek kaybolmaz. */
    @Test
    void hideBetweenSnapshotAndMarkKeepsUrgencyAndRejectsTheOldSummary() {
        List<Long> ids = reviews(6);
        RabbitTemplate slow = mock(RabbitTemplate.class);
        when(slow.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            moderation.hide(admin, ids.getFirst(), "Uygunsuz");
            return result;
        });
        requester(slow).requestDue();
        assertEquals(1, requestFor(5_000).get("data").get("contentVersion").asLong());

        handler.handle(generated(UUID.randomUUID().toString(), 1));
        assertTrue(summaries.visible(product, 5).isEmpty());

        requesterWithDebounce().requestDue(); // 5 dk beklenmeden
        JsonNode second = requestFor(5_000);
        assertNotNull(second, "acil istek kaybolmamalı");
        assertEquals(2, second.get("data").get("contentVersion").asLong());
        second.get("data").get("reviews").forEach(r -> assertFalse(r.get("reviewId").asLong() == ids.getFirst()));
    }

    /** Gizle → geri al → gizle: her ara sürümün geç gelen özeti reddedilir. */
    @Test
    void hideRestoreHideRejectsEverySummaryOfTheEarlierVersions() {
        List<Long> ids = reviews(6);
        moderation.hide(admin, ids.getFirst(), "1");
        moderation.restore(admin, ids.getFirst());
        moderation.hide(admin, ids.getFirst(), "2");
        assertEquals(4L, column("content_version"));
        for (long version = 1; version <= 3; version++) {
            handler.handle(generated(UUID.randomUUID().toString(), version));
            assertTrue(summaries.visible(product, 5).isEmpty(), "sürüm " + version);
        }
        handler.handle(generated(UUID.randomUUID().toString(), 4));
        assertTrue(summaries.visible(product, 5).isPresent());
    }

    /** Gizleme, aynı anda gelen eski özet ve puan sayımı: kilitlenme yok, gizlenen içeriğin özeti görünmez. */
    @Test
    void concurrentHideAndSummariesNeverDeadlockNorShowTheHiddenReview() throws Exception {
        List<Long> ids = reviews(16);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 10; round++) {
                long version = column("content_version");
                long hidden = ids.get(round);
                String id = UUID.randomUUID().toString();
                CyclicBarrier barrier = new CyclicBarrier(4);
                List<Callable<Void>> tasks = List.of(
                        () -> { barrier.await(); moderation.hide(admin, hidden, "x"); return null; },
                        () -> { barrier.await(); handler.handle(generated(id, version)); return null; },
                        () -> { barrier.await(); handler.handle(generated(id, version)); return null; },
                        () -> { barrier.await(); recompute(); return null; });
                for (Future<Void> f : pool.invokeAll(tasks, 60, TimeUnit.SECONDS)) {
                    f.get();
                }
                assertTrue(summaries.visible(product, 6).isEmpty(), "tur " + round);
                assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM processed_messages WHERE message_id = ?",
                        Integer.class, id));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** Yayın onayı gelmezse (nack/zaman aşımı) işaret değişmez. */
    @Test
    void missingConfirmLeavesTheMark() {
        reviews(5);
        RabbitTemplate nack = mock(RabbitTemplate.class);
        when(nack.invoke(any())).thenAnswer(call -> {
            rabbit.invoke(call.getArgument(0));
            throw new org.springframework.amqp.AmqpIOException(new java.io.IOException("nack"));
        });

        assertEquals(0, requester(nack).requestDue());

        assertEquals(0L, column("summary_requested_version"));
        assertEquals(1, requester(rabbit).requestDue());
    }

    /** Aynı tur art arda çağrılınca süre dolduktan sonra yalnızca bir istek gider. */
    @Test
    void expiredRequestIsResentOnlyOnce() {
        reviews(5);
        requester(rabbit).requestDue();
        jdbc.update("UPDATE product_review_stats SET summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?", product);
        drain();
        for (int i = 0; i < 10; i++) {
            requester(rabbit).requestDue();
        }
        assertNotNull(requestFor(5_000));
        assertNull(requestFor(500));
    }

    /** Ortalama: 2 ondalık HALF_UP (8 puan, toplam 33 → 4,125 → 4,13). */
    @Test
    void averageIsRoundedHalfUp() {
        reviews(5); // 5 × 5
        data.review(product, data.user("A", "B"), 4, null, "PUBLISHED");
        data.review(product, data.user("A", "B"), 3, null, "PUBLISHED");
        data.review(product, data.user("A", "B"), 1, null, "PUBLISHED");
        recompute();
        requester(rabbit).requestDue();
        assertEquals("4.13", requestFor(5_000).get("data").get("averageRating").decimalValue().toPlainString());
    }

    /** Filtreye 4000 karakterlik kötü niyetli özet: ürün kilidi uzun süre tutulmaz. */
    @Test
    void contentFilterIsFastOnHostileSummaries() {
        reviews(5);
        int i = 0;
        for (String s : new String[]{"a".repeat(4000), "a ".repeat(2000), "a.".repeat(2000), "0 ".repeat(2000),
                "www".repeat(1333), "a@".repeat(2000), "İ".repeat(4000), "ä".repeat(2000)}) {
            String label = "özet " + i++;
            assertTimeout(Duration.ofSeconds(2), () -> handler.handle(new ReviewSummaryGenerated(
                    UUID.randomUUID().toString(), Instant.now(), null, data.sentRequest(product, 1), product, 1, s, 5, "m",
                    Instant.now())), label);
        }
    }

    // ------------------------------------------------ yardımcılar

    private ReviewSummaryGenerated generated(String messageId, long version) {
        return new ReviewSummaryGenerated(messageId, Instant.now(), null, data.sentRequest(product, version), product, version, CLEAN, 5,
                "m", Instant.now());
    }

    private ReviewSummaryFailed failed(UUID requestId, long version) {
        return new ReviewSummaryFailed(UUID.randomUUID().toString(), Instant.now(), null, requestId, product, version,
                "INVALID_REQUEST", false, null);
    }

    private ReviewSummaryRequester requester(RabbitTemplate template) {
        return new ReviewSummaryRequester(namedJdbc, transactionManager, template, json, Duration.ZERO,
                Duration.ofHours(6), 1200);
    }

    private ReviewSummaryRequester requesterWithDebounce() {
        return new ReviewSummaryRequester(namedJdbc, transactionManager, rabbit, json, Duration.ofMinutes(5),
                Duration.ofHours(6), 1200);
    }

    private List<Long> reviews(int count) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(data.review(product, data.user("Yazan", "Kişi"), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED"));
        }
        recompute();
        return ids;
    }

    private void recompute() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
    }

    private long column(String name) {
        return jdbc.queryForObject("SELECT " + name + " FROM product_review_stats WHERE product_id = ?", Long.class, product);
    }

    private JsonNode requestFor(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Message message = rabbit.receive(REQUESTS_QUEUE, 200);
            if (message != null) {
                JsonNode body = json.readTree(message.getBody());
                if (body.get("data").get("productId").asLong() == product) {
                    return body;
                }
            }
        }
        return null;
    }

    private void drain() {
        while (rabbit.receive(REQUESTS_QUEUE) != null) {
            // önceki testlerden kalanlar
        }
    }
}
