package com.sarikaya.e_ticaret.review.repository;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.entity.ProductReview;
import com.sarikaya.e_ticaret.review.entity.ProductReviewRevision;
import com.sarikaya.e_ticaret.review.entity.ReviewStatus;
import com.sarikaya.e_ticaret.review.entity.ReviewVote;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** V23: yorum tabloları, kısıtları ve entity eşlemesi (ddl-auto=validate ile birlikte). */
@IntegrationTest
class ReviewSchemaTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProductReviewRepository reviews;
    @Autowired private ProductReviewRevisionRepository revisions;
    @Autowired private ReviewVoteRepository votes;
    @Autowired private PlatformTransactionManager transactionManager;

    private ReviewTestData data;
    private long product;
    private long user;
    private long otherUser;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
        user = data.user("Berke", "Güz");
        otherUser = data.user("Ayşe", "Kaya");
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    @Test
    void sameUserCanHaveSeveralActiveReviewsOnOneProduct() {
        for (String status : List.of("PUBLISHED", "PUBLISHED", "IN_REVIEW", "REJECTED", "HIDDEN")) {
            data.review(product, user, 4, null, status);
        }
        assertEquals(5, jdbc.queryForObject("SELECT count(*) FROM product_reviews WHERE product_id = ? AND user_id = ?",
                Integer.class, product, user));
    }

    @Test
    @Disabled("SINIRSIZ YORUM (sahip kararı 2026-12-11); tek yorum kuralı geri açılırsa bu test de açılır")
    void secondActiveReviewOfSameUserForSameProductIsRejected() {
        data.review(product, user, 5, null, "PUBLISHED");

        for (String status : List.of("PUBLISHED", "IN_REVIEW", "REJECTED", "HIDDEN")) {
            assertThrows(DataIntegrityViolationException.class,
                    () -> data.review(product, user, 4, null, status), status);
        }
        // Başka kullanıcı aynı ürüne yazabilir.
        data.review(product, otherUser, 4, null, "PUBLISHED");
    }

    @Test
    @Disabled("SINIRSIZ YORUM (sahip kararı 2026-12-11); tek yorum kuralı geri açılırsa bu test de açılır")
    void hiddenReviewAlsoBlocksASecondOne() {
        data.review(product, user, 5, null, "HIDDEN");

        assertThrows(DataIntegrityViolationException.class, () -> data.review(product, user, 4, null, "PUBLISHED"));
    }

    @Test
    void afterSoftDeleteUserCanWriteAgainAndOldRowStays() {
        long first = data.review(product, user, 2, "İlk yorumum buydu.", "PUBLISHED");
        jdbc.update("UPDATE product_reviews SET status = 'DELETED', deleted_at = now() WHERE id = ?", first);

        long second = data.review(product, user, 5, "Yeniden yazdım, güzel.", "PUBLISHED");

        assertTrue(second != first);
        assertEquals(2, jdbc.queryForObject(
                "SELECT count(*) FROM product_reviews WHERE product_id = ? AND user_id = ?", Integer.class, product, user));
        // İkinci silinmiş satır da tutulabilir (geçmiş kaybolmaz).
        jdbc.update("UPDATE product_reviews SET status = 'DELETED', deleted_at = now() WHERE id = ?", second);
        data.review(product, user, 3, null, "PUBLISHED");
    }

    @Test
    void ratingMustBeBetweenOneAndFive() {
        assertThrows(DataIntegrityViolationException.class, () -> data.review(product, user, 0, null, "PUBLISHED"));
        assertThrows(DataIntegrityViolationException.class, () -> data.review(product, user, 6, null, "PUBLISHED"));
        data.review(product, user, 1, null, "PUBLISHED");
        data.review(product, otherUser, 5, null, "PUBLISHED");
    }

    @Test
    void bodyLengthIsTenToTwoThousandCharactersCountedAsCodePoints() {
        assertThrows(DataIntegrityViolationException.class,
                () -> data.review(product, user, 4, "123456789", "PUBLISHED"));
        assertThrows(DataIntegrityViolationException.class,
                () -> data.review(product, user, 4, "a".repeat(2001), "PUBLISHED"));
        // 2000 emoji: 4000 UTF-16 birimi ama 2000 karakter; kabul edilir.
        long id = data.review(product, user, 4, "😀".repeat(2000), "PUBLISHED");
        assertNotNull(id);
        data.review(product, otherUser, 4, "1234567890", "PUBLISHED");
    }

    @Test
    void unknownStatusModeAndRejectReasonAreRejected() {
        assertThrows(DataIntegrityViolationException.class, () -> data.review(product, user, 4, null, "SPAM"));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO product_reviews (product_id, user_id, rating, display_name, display_name_mode, status)
                VALUES (?, ?, 4, 'x', 'NICK', 'PUBLISHED')""", product, user));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO product_reviews (product_id, user_id, rating, display_name, display_name_mode, status,
                                             reject_reason)
                VALUES (?, ?, 4, 'x', 'MASKED', 'REJECTED', 'RUDE')""", product, user));
        jdbc.update("""
                INSERT INTO product_reviews (product_id, user_id, rating, display_name, display_name_mode, status,
                                             reject_reason)
                VALUES (?, ?, 4, 'x', 'MASKED', 'REJECTED', 'FORMAT')""", product, user);
    }

    @Test
    void sameUserCannotVoteTwiceForSameReview() {
        long review = data.review(product, user, 5, null, "PUBLISHED");
        jdbc.update("INSERT INTO review_votes (review_id, user_id) VALUES (?, ?)", review, otherUser);

        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("INSERT INTO review_votes (review_id, user_id) VALUES (?, ?)", review, otherUser));
    }

    @Test
    void helpfulCountCannotBeNegative() {
        long review = data.review(product, user, 5, null, "PUBLISHED");

        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("UPDATE product_reviews SET helpful_count = -1 WHERE id = ?", review));
    }

    @Test
    void entitiesMapToTables() {
        ProductReview review = new ProductReview();
        review.setProductId(product);
        review.setUserId(user);
        review.setRating(4);
        review.setBody("Taze geldi, teşekkürler.");
        review.setDisplayName("B**** G**");
        review.setDisplayNameMode(NameDisplay.MASKED);
        review.setStatus(ReviewStatus.IN_REVIEW);
        review.setFilterReasons("LINK,CONTACT");
        review = reviews.saveAndFlush(review);

        ProductReviewRevision revision = new ProductReviewRevision();
        revision.setReviewId(review.getId());
        revision.setRating(3);
        revision.setBody("Eski metin burada.");
        revision.setDisplayName("B. G.");
        revision.setDisplayNameMode(NameDisplay.INITIALS);
        revision.setStatus(ReviewStatus.PUBLISHED);
        revision.setWrittenAt(review.getCreatedAt());
        revisions.saveAndFlush(revision);

        votes.saveAndFlush(new ReviewVote(review.getId(), otherUser));

        ProductReview loaded = reviews.findById(review.getId()).orElseThrow();
        assertEquals(4, loaded.getRating());
        assertEquals(ReviewStatus.IN_REVIEW, loaded.getStatus());
        assertEquals(0, loaded.getHelpfulCount());
        assertNotNull(loaded.getCreatedAt());
        assertEquals(1, revisions.findAllByReviewIdOrderByIdAsc(review.getId()).size());
        assertTrue(votes.existsByIdReviewIdAndIdUserId(review.getId(), otherUser));
        assertEquals(1, votes.countByIdReviewId(review.getId()));
    }

    @Test
    void activeReviewLookupIgnoresDeletedOnes() {
        long deleted = data.review(product, user, 2, null, "PUBLISHED");
        jdbc.update("UPDATE product_reviews SET status = 'DELETED' WHERE id = ?", deleted);
        long active = data.review(product, user, 5, null, "HIDDEN");

        assertEquals(active, reviews.findActive(product, user).orElseThrow().getId());
        assertTrue(reviews.findActive(product, otherUser).isEmpty());

        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                assertEquals(ReviewStatus.HIDDEN, reviews.findByIdForUpdate(active).orElseThrow().getStatus()));
    }

    @Test
    void orderItemsHaveProductIndex() {
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM pg_indexes WHERE tablename = 'order_items'
                  AND indexdef LIKE '%(order_id, product_id)%'""", Integer.class));
    }
}
