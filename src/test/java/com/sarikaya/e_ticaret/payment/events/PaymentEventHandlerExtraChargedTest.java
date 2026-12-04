package com.sarikaya.e_ticaret.payment.events;

import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.alerts.ExtraPaymentAlerts;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlert;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlertRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.payment.service.PaymentResultWaiters;
import com.sarikaya.e_ticaret.payment.service.PaymentService;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PaymentExtraCharged (status EXTRA_CHARGED): "bu denemeden para çekildi ama siparişe sayılamaz".
 * Deneme hiçbir zaman siparişe sayılmaz, her zaman tam bir uyarısı olur; aynı denemenin sonraki
 * FAILED olayı bu bilgiyi silmez. Ayrıca aynı denemenin ikinci PaymentVerifying'i ikinci uyarı açmaz.
 */
class PaymentEventHandlerExtraChargedTest {
    private static final UUID OLD = UUID.fromString("0b6c1f7e-aaaa-4222-8333-944455566677");
    private static final UUID NEW = UUID.fromString("0b6c1f7e-bbbb-4222-8333-944455566677");

    private final ProcessedMessages processed = mock(ProcessedMessages.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PaymentAlertRepository alertRepo = mock(PaymentAlertRepository.class);
    private final List<PaymentAlert> alerts = new ArrayList<>();
    private Clock clock = Clock.fixed(Instant.parse("2026-11-12T10:00:30Z"), ZoneOffset.UTC);
    private Payment payment;

    @BeforeEach
    void setUp() {
        when(processed.markProcessed(anyString(), anyString())).thenReturn(true);
        User user = User.builder().id(7L).username("buyer").build();
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        when(alertRepo.existsByAttemptId(any())).thenAnswer(inv ->
                alerts.stream().anyMatch(a -> a.getAttemptId().equals(inv.getArgument(0))));
        when(alertRepo.findByAttemptId(any())).thenAnswer(inv ->
                alerts.stream().filter(a -> a.getAttemptId().equals(inv.getArgument(0))).findFirst());
        when(alertRepo.save(any(PaymentAlert.class))).thenAnswer(inv -> {
            alerts.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        Order order = new Order();
        order.setId(42L);
        order.setUser(user);
        payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.setAttemptId(NEW);
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
    }

    private PaymentEventHandler handler() {
        PaymentService paymentService = new PaymentService(mock(OrderRepository.class), payments,
                mock(ProductRepository.class), users, mock(CartItemRepository.class),
                mock(IyzicoServiceClient.class), mock(OutboxRelay.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), null);
        return new PaymentEventHandler(processed, payments, paymentService, new ExtraPaymentAlerts(alertRepo),
                new PaymentResultWaiters(), clock);
    }

    @Test
    void extraChargeOnPaidOrderOpensSecondPaymentAlertAndKeepsOrderPaid() {
        PaymentEventHandler handler = handler();
        handler.handle("m-1", event("SUCCEEDED", NEW, 10L, null));
        handler.handle("m-2", event("EXTRA_CHARGED", OLD, 11L, "Aynı sipariş için ikinci başarılı ödeme."));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(NEW, payment.getAttemptId());
        assertEquals(List.of(OLD), alerted());
        assertEquals(PaymentAlert.Kind.SECOND_PAYMENT, alerts.get(0).getKind());
        assertEquals("EXTRA_CHARGED", payment.outcome(OLD).orElseThrow().getStatus());
    }

    @Test
    void extraChargeOnCurrentAttemptIsNeverCountedOrderStaysPending() {
        PaymentEventHandler handler = handler();
        handler.handle("m-1", event("EXTRA_CHARGED", NEW, 10L, null));

        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals(OrderStatus.PAYMENT_PENDING, payment.getOrder().getStatus());
        assertEquals(List.of(NEW), alerted());
    }

    @Test
    void extraChargeOnExpiredOrderIsLatePayment() {
        payment.setStatus(PaymentStatus.EXPIRED);
        payment.getOrder().setStatus(OrderStatus.PAYMENT_EXPIRED);

        handler().handle("m-1", event("EXTRA_CHARGED", OLD, 10L, null));

        assertEquals(PaymentStatus.EXPIRED, payment.getStatus());
        assertEquals(List.of(OLD), alerted());
        assertEquals(PaymentAlert.Kind.LATE_PAYMENT, alerts.get(0).getKind());
    }

    @Test
    void laterFailureOfSameAttemptDoesNotEraseExtraCharge() {
        PaymentEventHandler handler = handler();
        handler.handle("m-1", event("SUCCEEDED", NEW, 10L, null));
        handler.handle("m-2", event("EXTRA_CHARGED", OLD, 11L, null));
        handler.handle("m-3", event("FAILED", OLD, 12L, "cancelled"));

        assertEquals("EXTRA_CHARGED", payment.outcome(OLD).orElseThrow().getStatus());
        assertEquals(List.of(OLD), alerted());
        assertTrue(alerts.get(0).getResolvedAt() == null, "uyarı açık kalır");
        assertEquals(PaymentStatus.PAID, payment.getStatus());
    }

    @Test
    void extraChargeDeliveredAfterNewerFailureIsStillKept() {
        PaymentEventHandler handler = handler();
        handler.handle("m-3", event("FAILED", OLD, 12L, "cancelled"));
        handler.handle("m-2", event("EXTRA_CHARGED", OLD, 11L, null));

        assertEquals("EXTRA_CHARGED", payment.outcome(OLD).orElseThrow().getStatus());
        assertEquals(List.of(OLD), alerted());
    }

    @Test
    void extraChargeThatLaterSucceedsIsCountedAndItsAlertClosed() {
        // Sözleşme: aynı deneme EXTRA_CHARGED'dan sonra daha yüksek sırayla SUCCEEDED'e geçebilir.
        PaymentEventHandler handler = handler();
        handler.handle("m-1", event("EXTRA_CHARGED", OLD, 11L, null));
        handler.handle("m-2", event("SUCCEEDED", OLD, 12L, null));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OLD, payment.getAttemptId());
        assertEquals(List.of(OLD), alerted(), "tek uyarı");
        assertTrue(alerts.get(0).getResolvedAt() != null, "sayılan denemenin uyarısı kapanır");
        assertTrue(alerts.get(0).isAutoResolved());
    }

    @Test
    void lateExtraChargeAfterNewerSuccessOfSameAttemptChangesNothing() {
        PaymentEventHandler handler = handler();
        handler.handle("m-2", event("SUCCEEDED", OLD, 12L, null));
        handler.handle("m-1", event("EXTRA_CHARGED", OLD, 11L, null));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OLD, payment.getAttemptId());
        assertEquals(List.of(), alerted());
    }

    @Test
    void extraChargeThenVerifyingThenFailedKeepsMoneyTrail() {
        PaymentEventHandler handler = handler();
        handler.handle("m-0", event("SUCCEEDED", NEW, 10L, null));
        handler.handle("m-1", event("EXTRA_CHARGED", OLD, 11L, null));
        handler.handle("m-2", event("VERIFYING", OLD, 12L, null));
        handler.handle("m-3", event("FAILED", OLD, 13L, "cancelled"));

        assertEquals("EXTRA_CHARGED", payment.outcome(OLD).orElseThrow().getStatus(),
                "para çekildi bilgisi sonraki FAILED ile silinmez");
        assertEquals(List.of(OLD), alerted());
        assertTrue(alerts.get(0).getResolvedAt() == null);
        assertEquals(NEW, payment.getAttemptId());
    }

    @Test
    void secondVerifyingOfSameAttemptIsAnUpdateNotASecondAlert() {
        PaymentEventHandler handler = handler();
        handler.handle("m-1", event("SUCCEEDED", NEW, 10L, null));
        handler.handle("m-2", event("VERIFYING", OLD, 11L, null));
        handler.handle("m-3", event("VERIFYING", OLD, 14L, "Aynı sipariş için ikinci başarılı ödeme; admin incelemeli."));

        assertEquals(List.of(OLD), alerted());
        assertEquals(14L, payment.outcome(OLD).orElseThrow().getLastSequence());
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(NEW, payment.getAttemptId());
    }

    @Test
    void extraChargeWithoutOrderBecomesOrphanAlertAfterGracePeriod() {
        clock = Clock.fixed(Instant.parse("2026-11-12T10:03:00Z"), ZoneOffset.UTC);
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.empty());

        handler().handle("m-1", event("EXTRA_CHARGED", OLD, 10L, null));

        assertEquals(List.of(OLD), alerted());
        assertEquals(PaymentAlert.Kind.ORPHAN_PAYMENT, alerts.get(0).getKind());
    }

    private List<UUID> alerted() {
        return alerts.stream().map(PaymentAlert::getAttemptId).toList();
    }

    private static PaymentEvent event(String status, UUID attemptId, Long sequence, String reason) {
        String type = switch (status) {
            case "SUCCEEDED" -> "PaymentSucceeded";
            case "FAILED" -> "PaymentFailed";
            case "VERIFYING" -> "PaymentVerifying";
            default -> "PaymentExtraCharged";
        };
        return new PaymentEvent("m", type, 1, "2026-11-12T10:00:00Z", "t".repeat(32),
                new PaymentEvent.Data(attemptId, 42L, status, new BigDecimal("25.00"), "TRY", false,
                        "iyzico-" + attemptId.toString().substring(9, 13), reason),
                sequence);
    }
}
