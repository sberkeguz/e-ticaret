package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.entity.ProductReview;
import com.sarikaya.e_ticaret.review.entity.ProductReviewStats;
import com.sarikaya.e_ticaret.review.entity.ReviewStatus;
import com.sarikaya.e_ticaret.review.repository.ProductReviewRepository;
import com.sarikaya.e_ticaret.review.repository.ProductReviewStatsRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sayılar ürünün PUBLISHED yorumlarından baştan hesaplanır; ürün satırı aynı zamanda kilittir. */
@IntegrationTest
class ReviewStatsServiceTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReviewStatsService statsService;
    @Autowired private ProductReviewStatsRepository statsRepository;
    @Autowired private ProductReviewRepository reviews;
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

    @Test
    void lockCreatesAnEmptyRowOnceAndRecomputeOfNothingIsZero() {
        tx.executeWithoutResult(s -> {
            statsService.lockStats(product);
            statsService.lockStats(product);
            statsService.recompute(product);
        });

        ProductReviewStats stats = stats();
        assertEquals(0, stats.getRatingCount());
        assertEquals(0, stats.getRatingSum());
        assertEquals(0, stats.getTextCount());
        assertEquals(0, stats.getContentVersion());
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM product_review_stats WHERE product_id = ?", Integer.class, product));
    }

    @Test
    void onlyPublishedReviewsAreCountedWithDistribution() {
        data.review(product, data.user("A", "A"), 5, "Harika ürün, çok taze.", "PUBLISHED");
        data.review(product, data.user("B", "B"), 5, null, "PUBLISHED");
        data.review(product, data.user("C", "C"), 4, "Güzel ama biraz pahalı.", "PUBLISHED");
        data.review(product, data.user("D", "D"), 1, null, "PUBLISHED");
        data.review(product, data.user("E", "E"), 3, "Gizlenen yorum metni.", "HIDDEN");
        data.review(product, data.user("F", "F"), 2, "İncelemedeki yorum metni.", "IN_REVIEW");
        data.review(product, data.user("G", "G"), 2, "Reddedilen yorum metni.", "REJECTED");
        data.review(product, data.user("H", "H"), 1, "Silinen yorum metni.", "DELETED");

        recompute();

        ProductReviewStats stats = stats();
        assertEquals(4, stats.getRatingCount());
        assertEquals(15, stats.getRatingSum());
        assertEquals(2, stats.getTextCount());
        assertEquals(1, stats.getCount1());
        assertEquals(0, stats.getCount2());
        assertEquals(0, stats.getCount3());
        assertEquals(1, stats.getCount4());
        assertEquals(2, stats.getCount5());
    }

    @Test
    void recomputeFixesDriftInsteadOfAddingToIt() {
        data.review(product, data.user("A", "A"), 4, null, "PUBLISHED");
        recompute();
        jdbc.update("UPDATE product_review_stats SET rating_count = 99, count_4 = 99 WHERE product_id = ?", product);

        recompute();

        assertEquals(1, stats().getRatingCount());
        assertEquals(1, stats().getCount4());
    }

    @Test
    void contentVersionChangesOnlyWhenPublishedTextSetChanges() {
        recompute();
        assertEquals(0, stats().getContentVersion());

        long text = data.review(product, data.user("A", "A"), 5, "Harika ürün, çok taze.", "PUBLISHED");
        recompute();
        assertEquals(1, stats().getContentVersion());
        assertNotNull(stats().getContentChangedAt());

        // Değişiklik yoksa sürüm sabit.
        recompute();
        assertEquals(1, stats().getContentVersion());

        // Metinsiz puan ve yayında olmayan metin, metin kümesini değiştirmez.
        data.review(product, data.user("B", "B"), 3, null, "PUBLISHED");
        data.review(product, data.user("C", "C"), 1, "İncelemedeki yorum metni.", "IN_REVIEW");
        recompute();
        assertEquals(1, stats().getContentVersion());

        // Metinli yorumun puanı ya da metni değişince, gizlenince ve geri alınınca sürüm artar.
        jdbc.update("UPDATE product_reviews SET rating = 4 WHERE id = ?", text);
        recompute();
        assertEquals(2, stats().getContentVersion());
        jdbc.update("UPDATE product_reviews SET body = 'Düzenlenmiş metin burada.' WHERE id = ?", text);
        recompute();
        assertEquals(3, stats().getContentVersion());
        jdbc.update("UPDATE product_reviews SET status = 'HIDDEN' WHERE id = ?", text);
        recompute();
        assertEquals(4, stats().getContentVersion());
        assertEquals(0, stats().getTextCount());
        jdbc.update("UPDATE product_reviews SET status = 'PUBLISHED' WHERE id = ?", text);
        recompute();
        assertEquals(5, stats().getContentVersion());
    }

    @Test
    void pendingJpaChangesAreFlushedBeforeCounting() {
        long user = data.user("A", "A");
        tx.executeWithoutResult(s -> {
            statsService.lockStats(product);
            ProductReview review = new ProductReview();
            review.setProductId(product);
            review.setUserId(user);
            review.setRating(5);
            review.setDisplayName("A. A.");
            review.setDisplayNameMode(NameDisplay.INITIALS);
            review.setStatus(ReviewStatus.PUBLISHED);
            reviews.save(review);
            statsService.recompute(product);
        });

        assertEquals(1, stats().getRatingCount());
    }

    @Test
    void lockAndRecomputeRequireTheCallersTransaction() {
        assertThrows(IllegalTransactionStateException.class, () -> statsService.lockStats(product));
        assertThrows(IllegalTransactionStateException.class, () -> statsService.recompute(product));
    }

    @Test
    void recomputeWithoutLockedRowFails() {
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> statsService.recompute(product)));
    }

    @Test
    void secondWriterWaitsForTheFirstOnesProductLock() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<?> first = executor.submit(() -> tx.executeWithoutResult(s -> {
                statsService.lockStats(product);
                locked.countDown();
                await(release);
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS));

            Future<?> second = executor.submit(() -> tx.executeWithoutResult(s -> statsService.lockStats(product)));
            assertThrows(TimeoutException.class, () -> second.get(500, TimeUnit.MILLISECONDS));

            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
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

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
