package com.sarikaya.e_ticaret.payment.events;

import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.alerts.ExtraPaymentAlerts;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlert;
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
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Olay sırası (sequence) yalnızca ödeme kaydının ait olduğu denemenin olaylarıyla karşılaştırılır;
 * başka bir denemenin olayı sırayı yükseltip mevcut denemenin kendi sonucunu "eski" diye attıramaz.
 * Ayrıca incelemedeki (REVIEW) denemenin yanında başka denemenin kesin başarısı geldiğinde sipariş
 * o parayla ödenir; sayılmayan incelemedeki deneme için tek bir ikinci ödeme uyarısı açılır.
 */
class PaymentEventHandlerSequencePerAttemptTest {
    private static final UUID OLD = UUID.fromString("0b6c1f7e-aaaa-4222-8333-944455566677");
    private static final UUID NEW = UUID.fromString("0b6c1f7e-bbbb-4222-8333-944455566677");

    private final ProcessedMessages processed = mock(ProcessedMessages.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ExtraPaymentAlerts extraPayments = mock(ExtraPaymentAlerts.class);
    private final PaymentService paymentService = new PaymentService(
            mock(OrderRepository.class), payments, mock(ProductRepository.class), users,
            mock(CartItemRepository.class), mock(IyzicoServiceClient.class), mock(OutboxRelay.class),
            new TransactionTemplate(mock(PlatformTransactionManager.class)), null);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-12T10:00:30Z"), ZoneOffset.UTC);
    private final PaymentEventHandler handler = new PaymentEventHandler(
            processed, payments, paymentService, extraPayments, new PaymentResultWaiters(), clock);

    private Payment payment;

    @BeforeEach
    void setUp() {
        when(processed.markProcessed(anyString(), anyString())).thenReturn(true);
        User user = User.builder().id(7L).username("buyer").build();
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        Order order = new Order();
        order.setId(42L);
        order.setUser(user);
        payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
    }

    @Test
    void lateSuccessOfCurrentAttemptIsNotSkippedAfterAnotherAttemptsLatePayment() {
        // Sipariş süresi dolmuş; iki denemenin de parası geç geliyor. İkisi de admin uyarısı olmalı.
        payment.setAttemptId(NEW);
        payment.setStatus(PaymentStatus.EXPIRED);
        payment.getOrder().setStatus(OrderStatus.PAYMENT_EXPIRED);

        handler.handle("m-1", event("m-1", "SUCCEEDED", OLD, 21L));
        handler.handle("m-2", event("m-2", "SUCCEEDED", NEW, 20L));

        verify(extraPayments, times(2)).record(any(), eq(PaymentAlert.Kind.LATE_PAYMENT), anyString());
    }

    @Test
    void currentAttemptFailureIsNotSkippedBecauseAnotherAttemptRaisedTheSequence() {
        // NEW incelemede; OLD'un "doğrulanıyor" olayı (21) uyarı açar ama NEW'in sırasını etkilemez.
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "VERIFYING", NEW, 19L));
        handler.handle("m-2", event("m-2", "VERIFYING", OLD, 21L));

        handler.handle("m-3", event("m-3", "FAILED", NEW, 20L));

        // Asıl amaç: NEW'in kesin reddi (20), OLD'un 21'i yüzünden "eski olay" sayılıp atlanmaz.
        assertEquals("FAILED", payment.outcome(NEW).orElseThrow().getStatus(),
                "NEW'in reddi tabloya işlenmeli");
        // Uzlaştırma kuralı: SUCCEEDED yok, OLD hâlâ VERIFYING (para çekilmiş olabilir) → kayıt OLD'da REVIEW.
        // PENDING'e dönseydi müşteri yeniden ödeyebilir, OLD da başarılı olursa iki kez para çekilirdi.
        assertEquals(PaymentStatus.REVIEW, payment.getStatus());
        assertEquals(OLD, payment.getAttemptId());
        assertEquals(OrderStatus.PAYMENT_REVIEW, payment.getOrder().getStatus());
        // OLD için m-2'de açılan uyarı tektir (ikincisi yazılmaz); sayılınca sistem onu kapatır.
        verify(extraPayments, times(1)).record(argThat(data -> OLD.equals(data.attemptId())), any(), anyString());
        verify(extraPayments).resolveCounted(OLD, 42L);
    }

    @Test
    void sequenceStillGuardsAgainstOlderEventsOfTheSameAttempt() {
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "VERIFYING", NEW, 19L));
        handler.handle("m-2", event("m-2", "SUCCEEDED", NEW, 22L));

        handler.handle("m-3", event("m-3", "FAILED", NEW, 20L));   // aynı denemenin daha eski olayı

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(22L, payment.getLastEventSequence());
        assertEquals(NEW, payment.getLastEventAttemptId());
    }

    @Test
    void oldAttemptSuccessWhileNewUnderReviewPaysOrderAndAlertsOnceForUncountedReview() {
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "VERIFYING", NEW, 20L));

        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 21L));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
        assertEquals(OLD, payment.getAttemptId(), "kayıt parası kesin çekilen denemeye bakmalı");
        assertEquals("iyzico-aaaa", payment.getToken(), "iade gerekirse doğru iyzico ödemesi bulunmalı");
        // NEW siparişe sayılmıyor ama parası çekilmiş olabilir (VERIFYING): tam olarak bir uyarı, OLD için hiç.
        verify(extraPayments, times(1)).record(argThat(data -> NEW.equals(data.attemptId())),
                eq(PaymentAlert.Kind.SECOND_PAYMENT), anyString());
        verify(extraPayments, never()).record(argThat(data -> OLD.equals(data.attemptId())), any(), anyString());
    }

    @Test
    void reviewAttemptThatLaterSucceedsAfterSwitchIsReportedAsSecondPayment() {
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "VERIFYING", NEW, 20L));
        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 21L));
        handler.handle("m-3", event("m-3", "FAILED", NEW, 22L));      // NEW çekilmedi: sipariş ödenmiş kalır

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());

        handler.handle("m-4", event("m-4", "SUCCEEDED", NEW, 23L));   // gerçekten ikinci para

        verify(extraPayments, times(1)).record(argThat(data -> NEW.equals(data.attemptId())),
                eq(PaymentAlert.Kind.SECOND_PAYMENT), anyString());
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OLD, payment.getAttemptId());
    }

    private static PaymentEvent event(String messageId, String status, UUID attemptId, Long sequence) {
        String type = switch (status) {
            case "SUCCEEDED" -> "PaymentSucceeded";
            case "FAILED" -> "PaymentFailed";
            case "VERIFYING" -> "PaymentVerifying";
            default -> "PaymentRefunded";
        };
        return new PaymentEvent(messageId, type, 1, "2026-11-12T10:00:00Z", "t".repeat(32),
                new PaymentEvent.Data(attemptId, 42L, status, new BigDecimal("25.00"), "TRY", false,
                        "iyzico-" + attemptId.toString().substring(9, 13), "FAILED".equals(status) ? "cancelled" : null),
                sequence);
    }
}
