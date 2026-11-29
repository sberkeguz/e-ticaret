package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Senkron yolların (Form ve 3D dönüşü) denemenin sonucunu gerçek veritabanında payment_attempt_outcomes'a
 * kaydettiği (Payment üzerinden cascade) ve kargo gönderisi sorgusunun (hasShipment) gerçek tabloda
 * çalıştığı. Satırlar işlem bittikten sonra ayrı JDBC sorgusuyla okunur.
 */
@IntegrationTest
class SyncAttemptOutcomeIntegrationTest {
    @Autowired private PaymentService service;
    @Autowired private UserRepository users;
    @Autowired private OrderRepository orders;
    @Autowired private PaymentRepository payments;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private IyzicoServiceClient iyzicoService;

    private User user;
    private Order order;
    private Payment payment;
    private UUID attempt;

    @BeforeEach
    void setUp() {
        user = users.saveAndFlush(User.builder()
                .username("outcome-" + UUID.randomUUID()).password("test").role(Role.USER).build());
        order = new Order();
        order.setUser(user);
        order.setFirstName("Test");
        order.setLastName("Buyer");
        order.setPhone("05551234567");
        order.setCity("Istanbul");
        order.setDistrict("Kadikoy");
        order.setNeighborhood("Moda");
        order.setAddress("Test adres");
        order.setTotal(new BigDecimal("10.00"));
        order = orders.saveAndFlush(order);
        attempt = UUID.randomUUID();
        payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.setAttemptId(attempt);
        payment = payments.saveAndFlush(payment);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM order_shipments WHERE order_id = ?", order.getId());
        jdbc.update("DELETE FROM payment_attempt_outcomes WHERE payment_id = ?", payment.getId());
        jdbc.update("DELETE FROM payments WHERE id = ?", payment.getId());
        orders.deleteById(order.getId());
        users.deleteById(user.getId());
    }

    @Test
    void checkoutFormSuccessIsStoredInAttemptOutcomes() {
        when(iyzicoService.completeCheckoutForm(eq(attempt), any()))
                .thenReturn(new IyzicoServiceClient.AttemptResult(attempt, order.getId(), "SUCCEEDED", "iyz-form-1",
                        null, "t", null, null));

        assertEquals("success", service.completeCheckoutForm(attempt.toString(), "form-token"));

        Map<String, Object> row = outcomeRow();
        assertEquals("SUCCEEDED", row.get("status"));
        assertEquals("iyz-form-1", row.get("iyzico_payment_id"));
        assertEquals(0, new BigDecimal("10.00").compareTo((BigDecimal) row.get("amount")));
        assertEquals(order.getId(), ((Number) row.get("order_id")).longValue());
        assertEquals(payment.getId(), ((Number) row.get("payment_id")).longValue());
        assertNull(row.get("last_sequence"), "senkron sonucun sırası yok; olayın sırası sonra yazılır");
        assertEquals("PAID", jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment.getId()));
        assertEquals(attempt, jdbc.queryForObject("SELECT started_attempt_id FROM payments WHERE id = ?",
                UUID.class, payment.getId()));
    }

    @Test
    void threeDSDeclineIsStoredInAttemptOutcomesAndRecordStaysPending() {
        when(iyzicoService.completeThreeDS(eq(attempt), any()))
                .thenReturn(new IyzicoServiceClient.AttemptResult(attempt, order.getId(), "FAILED", null,
                        "kart reddedildi", "t", null, null));

        assertEquals("declined", service.completeThreeDS(new IyzicoServiceClient.ThreeDSCallback(
                "failure", null, "data", attempt.toString(), "0", "imza")));

        assertEquals("FAILED", outcomeRow().get("status"));
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, payment.getId()));
    }

    @Test
    void hasShipmentReflectsTheOrderShipmentsTable() {
        assertFalse(payments.hasShipment(order.getId()));

        jdbc.update("INSERT INTO order_shipments (order_id, request_no, status, status_at) VALUES (?, 1, 'REQUESTED', now())",
                order.getId());

        assertTrue(payments.hasShipment(order.getId()));
    }

    @Test
    void verifyingResultSetsThePersistentFlagAndIdColumnsMatchTheTokenLength() {
        when(iyzicoService.completeThreeDS(eq(attempt), any()))
                .thenReturn(new IyzicoServiceClient.AttemptResult(attempt, order.getId(), "VERIFYING", null,
                        null, "t", null, null));

        assertEquals("review", service.completeThreeDS(new IyzicoServiceClient.ThreeDSCallback(
                "success", null, "data", attempt.toString(), "1", "imza")));

        assertEquals(Boolean.TRUE, outcomeRow().get("verifying_reported"));
        // V22: tohumlamada payments.token (255) deneme satırına, oradan uyarıya kopyalanır.
        for (String table : new String[]{"payments", "payment_attempt_outcomes", "payment_alerts"}) {
            String column = table.equals("payments") ? "token" : "iyzico_payment_id";
            assertEquals(255, jdbc.queryForObject("SELECT character_maximum_length FROM information_schema.columns"
                    + " WHERE table_name = ? AND column_name = ?", Integer.class, table, column), table);
        }
    }

    private Map<String, Object> outcomeRow() {
        return jdbc.queryForMap("SELECT * FROM payment_attempt_outcomes WHERE attempt_id = ?", attempt);
    }
}
