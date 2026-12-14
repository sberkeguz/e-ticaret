package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.entity.ProductReviewStats;
import com.sarikaya.e_ticaret.review.repository.ProductReviewStatsRepository;
import com.sarikaya.e_ticaret.review.service.ReviewEligibility.Result;
import com.sarikaya.e_ticaret.user.entity.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: yorum çekirdeği (P1). Eşzamanlı yazmalarda sayıların ve content_version'ın doğruluğu, yorum hakkının
 * sipariş × ödeme durumu tablosunun tamamı.
 */
@IntegrationTest
class ReviewCoreQaTest {
    private static final int WRITERS = 6;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReviewStatsService statsService;
    @Autowired private ProductReviewStatsRepository statsRepository;
    @Autowired private ReviewEligibility eligibility;
    @Autowired private PlatformTransactionManager transactionManager;

    private ReviewTestData data;
    private TransactionTemplate tx;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        tx = new TransactionTemplate(transactionManager);
        product = data.product();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    /**
     * Sayı satırı henüz yokken aynı ürüne aynı anda yazan işlemler: ON CONFLICT yarışı hata vermemeli, her
     * işlem bir öncekinin yorumunu görmeli; sonuçta sayılar tam, content_version yazma sayısı kadar.
     */
    @Test
    void parallelWritersOnAFreshProductGiveExactCountsAndVersions() throws Exception {
        List<Long> users = new ArrayList<>();
        for (int i = 0; i < WRITERS; i++) {
            users.add(data.user("Yazar" + i, "Soyad"));
        }
        CyclicBarrier start = new CyclicBarrier(WRITERS);
        ExecutorService executor = Executors.newFixedThreadPool(WRITERS);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < WRITERS; i++) {
                int rating = i % 5 + 1;
                long user = users.get(i);
                futures.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    tx.executeWithoutResult(s -> {
                        statsService.lockStats(product);
                        data.review(product, user, rating, "Eşzamanlı yazılmış yorum " + user, "PUBLISHED");
                        statsService.recompute(product);
                    });
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        ProductReviewStats stats = statsRepository.findById(product).orElseThrow();
        assertEquals(WRITERS, stats.getRatingCount());
        assertEquals(WRITERS, stats.getTextCount());
        assertEquals(1 + 2 + 3 + 4 + 5 + 1, stats.getRatingSum());
        assertEquals(WRITERS, stats.getContentVersion(), "her yayındaki metin değişikliği sürümü bir artırmalı");
        assertEquals(stats.getRatingCount(), stats.getCount1() + stats.getCount2() + stats.getCount3()
                + stats.getCount4() + stats.getCount5());
    }

    /** Aynı içerik geri gelse bile (gizle → geri al) sürüm geri dönmez, hep artar. */
    @Test
    void contentVersionIsMonotonicAcrossHideAndRestore() {
        long user = data.user("Ali", "Veli");
        long review = data.review(product, user, 5, "Gayet taze geldi, teşekkürler.", "PUBLISHED");
        recompute();
        long v1 = stats().getContentVersion();
        for (String status : new String[]{"HIDDEN", "PUBLISHED", "HIDDEN", "PUBLISHED"}) {
            jdbc.update("UPDATE product_reviews SET status = ? WHERE id = ?", status, review);
            recompute();
        }
        assertEquals(v1 + 4, stats().getContentVersion());
        assertEquals(1, stats().getTextCount());
    }

    @Test
    void emojiAndMultibyteBodiesAreFingerprintedWithoutError() {
        long user = data.user("Ali", "Veli");
        data.review(product, user, 4, "👨‍👩‍👧 İĞÜŞÖÇ ığüşöç 李王 ".repeat(50).strip(), "PUBLISHED");
        recompute();
        assertEquals(1, stats().getTextCount());
        assertEquals(1, stats().getContentVersion());
    }

    /** Yorum hakkı: tüm sipariş durumu × ödeme durumu (ve ödemesiz) birleşimleri. */
    @Test
    void eligibilityForEveryOrderAndPaymentStatusCombination() {
        List<String> payments = new ArrayList<>();
        for (PaymentStatus status : PaymentStatus.values()) {
            payments.add(status.name());
        }
        payments.add(null);
        List<String> wrong = new ArrayList<>();
        for (OrderStatus order : OrderStatus.values()) {
            for (String payment : payments) {
                long user = data.user("Ali", "Veli");
                data.order(user, product, order.name(), payment);
                Result expected = expected(order, payment);
                Result actual = eligibility.evaluate(user, Role.USER, product);
                // SATIN ALMA ŞARTI KAPALI (2026-12-11): hak herkese açık; tablo yalnız rozeti denetler.
                // Şart geri açılırsa: if (expected != actual) {
                if (actual != Result.CAN_REVIEW) {
                    wrong.add(order + "+" + payment + ": " + actual + " (beklenen CAN_REVIEW)");
                }
                assertEquals(expected == Result.CAN_REVIEW, eligibility.verifiedPurchase(user, product),
                        order + "+" + payment);
            }
        }
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    void adminWithADeliveredOrderStillCannotReview() {
        long admin = data.user("Admin", "Kişi", "ADMIN");
        data.order(admin, product, "DELIVERED", "PAID");
        assertEquals(Result.ADMIN, eligibility.evaluate(admin, Role.ADMIN, product));
    }

    @Test
    void sameProductTwiceInOneOrderCountsOnce() {
        long user = data.user("Ali", "Veli");
        long order = data.order(user, product, "DELIVERED", "PAID");
        jdbc.update("""
                INSERT INTO order_items (order_id, product_id, product_name, price, quantity)
                VALUES (?, ?, 'Yorum ürünü', 10.00, 2)""", order, product);
        assertEquals(Result.CAN_REVIEW, eligibility.evaluate(user, Role.USER, product));
        assertTrue(eligibility.verifiedPurchase(user, product));
    }

    private static Result expected(OrderStatus order, String payment) {
        boolean collected = "PAID".equals(payment) || "REVIEW".equals(payment);
        if (!collected) {
            return Result.NOT_PURCHASED;
        }
        return switch (order) {
            case DELIVERED -> Result.CAN_REVIEW;
            case PREPARING, SHIPPED -> Result.NOT_DELIVERED;
            default -> Result.NOT_PURCHASED;
        };
    }

    private void recompute() {
        tx.executeWithoutResult(s -> {
            statsService.lockStats(product);
            statsService.recompute(product);
        });
    }

    private ProductReviewStats stats() {
        return statsRepository.findById(product).orElseThrow();
    }
}
