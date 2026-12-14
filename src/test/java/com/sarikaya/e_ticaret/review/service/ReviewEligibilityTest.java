package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ReviewEligibility.Result;
import com.sarikaya.e_ticaret.user.entity.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Yorum hakkı: siparişi DELIVERED ve ödemesi alınmış (PAID/REVIEW) olan yazabilir; PREPARING/SHIPPED ve
 * ödemesi alınmışsa "teslim bekleniyor"; kalan her durum "satın almadı". Admin hiç yazamaz.
 * Sipariş ve ödeme tablolarına yalnızca okuma yapılır.
 */
@IntegrationTest
class ReviewEligibilityTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReviewEligibility eligibility;

    private ReviewTestData data;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    @Test
    void deliveredAndCollectedCanReview() {
        assertEquals(Result.CAN_REVIEW, withOrder("DELIVERED", "PAID"));
        assertEquals(Result.CAN_REVIEW, withOrder("DELIVERED", "REVIEW"));
    }

    /** Şart kapalıyken sipariş durumu yorum hakkını etkilemez; "satın aldı" rozeti ise yalnız teslim alana çıkar. */
    @Test
    void anyoneCanReviewButBadgeStillNeedsDelivery() {
        long stranger = data.user("Ali", "Veli");
        assertEquals(Result.CAN_REVIEW, eligibility.evaluate(stranger, Role.USER, product));
        assertFalse(eligibility.verifiedPurchase(stranger, product));
        assertEquals(Result.CAN_REVIEW, withOrder("CANCELLED", "REFUNDED"));
        assertEquals(Result.CAN_REVIEW, withOrder("PREPARING", "PAID"));
    }

    @Test
    @Disabled("SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11); şart geri açılırsa bu test de açılır")
    void deliveredButNotCollectedCannotReview() {
        assertEquals(Result.NOT_PURCHASED, withOrder("DELIVERED", "REFUNDED"));
        assertEquals(Result.NOT_PURCHASED, withOrder("DELIVERED", "CANCELLED"));
        assertEquals(Result.NOT_PURCHASED, withOrder("DELIVERED", null));
    }

    @Test
    @Disabled("SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11); şart geri açılırsa bu test de açılır")
    void cancelledExpiredPendingAndReviewOrdersCannotReview() {
        assertEquals(Result.NOT_PURCHASED, withOrder("CANCELLED", "REFUNDED"));
        assertEquals(Result.NOT_PURCHASED, withOrder("CANCELLED", "PAID"));
        assertEquals(Result.NOT_PURCHASED, withOrder("PAYMENT_EXPIRED", "EXPIRED"));
        assertEquals(Result.NOT_PURCHASED, withOrder("PAYMENT_PENDING", "PENDING"));
        assertEquals(Result.NOT_PURCHASED, withOrder("PAYMENT_REVIEW", "REVIEW"));
    }

    @Test
    @Disabled("SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11); şart geri açılırsa bu test de açılır")
    void preparingOrShippedWithCollectedPaymentIsWaitingForDelivery() {
        assertEquals(Result.NOT_DELIVERED, withOrder("PREPARING", "PAID"));
        assertEquals(Result.NOT_DELIVERED, withOrder("SHIPPED", "PAID"));
        assertEquals(Result.NOT_DELIVERED, withOrder("SHIPPED", "REVIEW"));
        assertEquals(Result.NOT_PURCHASED, withOrder("PREPARING", "PENDING"));
    }

    @Test
    @Disabled("SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11); şart geri açılırsa bu test de açılır")
    void noOrderAtAllIsNotPurchased() {
        long user = data.user("Ali", "Veli");
        assertEquals(Result.NOT_PURCHASED, eligibility.evaluate(user, Role.USER, product));
    }

    @Test
    @Disabled("SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11); şart geri açılırsa bu test de açılır")
    void anyDeliveredOrderWinsOverOtherOrders() {
        long user = data.user("Ali", "Veli");
        data.order(user, product, "CANCELLED", "REFUNDED");
        data.order(user, product, "SHIPPED", "PAID");
        assertEquals(Result.NOT_DELIVERED, eligibility.evaluate(user, Role.USER, product));

        data.order(user, product, "DELIVERED", "PAID");
        assertEquals(Result.CAN_REVIEW, eligibility.evaluate(user, Role.USER, product));
    }

    @Test
    @Disabled("SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11); şart geri açılırsa bu test de açılır")
    void otherUsersOrderOrOtherProductDoesNotCount() {
        long buyer = data.user("Ali", "Veli");
        long other = data.user("Ayşe", "Kaya");
        long otherProduct = data.product();
        data.order(buyer, product, "DELIVERED", "PAID");
        data.order(other, otherProduct, "DELIVERED", "PAID");

        assertEquals(Result.NOT_PURCHASED, eligibility.evaluate(other, Role.USER, product));
        assertEquals(Result.NOT_PURCHASED, eligibility.evaluate(buyer, Role.USER, otherProduct));
    }

    @Test
    void adminIsAlwaysRejected() {
        long admin = data.user("Yönetici", "Bey", "ADMIN");
        data.order(admin, product, "DELIVERED", "PAID");

        assertEquals(Result.ADMIN, eligibility.evaluate(admin, Role.ADMIN, product));
    }

    @Test
    void verifiedPurchaseFollowsTheSameRule() {
        long user = data.user("Ali", "Veli");
        long orderId = data.order(user, product, "DELIVERED", "PAID");
        assertTrue(eligibility.verifiedPurchase(user, product));

        // Sipariş iptal/iade edilince rozet kendiliğinden kalkar (hak her istekte yeniden hesaplanır).
        jdbc.update("UPDATE payments SET status = 'REFUNDED' WHERE order_id = ?", orderId);
        jdbc.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", orderId);
        assertFalse(eligibility.verifiedPurchase(user, product));
    }

    private Result withOrder(String orderStatus, String paymentStatus) {
        long user = data.user("Ali", "Veli");
        data.order(user, product, orderStatus, paymentStatus);
        return eligibility.evaluate(user, Role.USER, product);
    }
}
