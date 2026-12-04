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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * iyzico-service değişikliği sonrası olay senaryoları:
 *  - aynı deneme için önce PaymentFailed, sonra daha yüksek sıralı PaymentSucceeded/Verifying
 *    (iptal edilen Ödeme Formu sonradan ödenmiş);
 *  - ödeme kaydı YENİ denemeye bakarken ESKİ denemenin başarı olayı gelir.
 * Sıra numarası iyzico-service'te genel artan sayaçtır (attempt_history.id), denemeye özel değildir.
 * Gerçek PaymentService.applyAttemptResult kullanılır: sipariş durumunun gerçekten değiştiği sınanır.
 */
class PaymentEventHandlerAttemptSwitchTest {
    private static final UUID OLD = UUID.fromString("0b6c1f7e-aaaa-4222-8333-944455566677");
    private static final UUID NEW = UUID.fromString("0b6c1f7e-bbbb-4222-8333-944455566677");

    private final ProcessedMessages processed = mock(ProcessedMessages.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CartItemRepository cartItems = mock(CartItemRepository.class);
    private final ExtraPaymentAlerts extraPayments = mock(ExtraPaymentAlerts.class);
    private final PaymentService paymentService = new PaymentService(
            mock(OrderRepository.class), payments, mock(ProductRepository.class), users, cartItems,
            mock(IyzicoServiceClient.class), mock(OutboxRelay.class),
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
        Order order = new Order();   // varsayılan: PAYMENT_PENDING
        order.setId(42L);
        order.setUser(user);
        payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
    }

    // ------------------------------------------------ aynı deneme: önce FAILED, sonra para çekildi

    @Test
    void sameAttemptFailedThenSucceededStillTakesMoneyIntoOrder() {
        payment.setAttemptId(OLD);

        handler.handle("m-1", event("m-1", "FAILED", OLD, 10L));
        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 11L));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
        assertEquals(11L, payment.getLastEventSequence());
        verify(extraPayments, never()).record(any(), any(), anyString());
    }

    @Test
    void sameAttemptFailedThenVerifyingPutsOrderUnderReview() {
        payment.setAttemptId(OLD);

        handler.handle("m-1", event("m-1", "FAILED", OLD, 10L));
        handler.handle("m-2", event("m-2", "VERIFYING", OLD, 11L));

        assertEquals(PaymentStatus.REVIEW, payment.getStatus());
        assertEquals(OrderStatus.PAYMENT_REVIEW, payment.getOrder().getStatus());
    }

    @Test
    void sameAttemptSuccessDeliveredBeforeOlderFailureStaysPaid() {
        // Kuyrukta yer değiştirmiş: başarı (11) önce, eski ret (10) sonra gelir.
        payment.setAttemptId(OLD);

        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 11L));
        handler.handle("m-1", event("m-1", "FAILED", OLD, 10L));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
    }

    @Test
    void failedThenSucceededForCancelledOrderOpensLatePaymentAlert() {
        payment.setAttemptId(OLD);
        handler.handle("m-1", event("m-1", "FAILED", OLD, 10L));
        payment.setStatus(PaymentStatus.CANCELLED);           // müşteri ret sonrası siparişi iptal etti
        payment.getOrder().setStatus(OrderStatus.CANCELLED);

        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 11L));

        verify(extraPayments).record(any(), eq(PaymentAlert.Kind.LATE_PAYMENT), anyString());
        assertEquals(OrderStatus.CANCELLED, payment.getOrder().getStatus());
    }

    // ------------------------------------------------ kayıt yeni denemede, eski denemenin parası geldi

    @Test
    void oldAttemptSuccessWhileNewAttemptPendingIsAppliedToOrder() {
        payment.setAttemptId(NEW);

        handler.handle("m-1", event("m-1", "SUCCEEDED", OLD, 20L));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
        assertEquals(OLD, payment.getAttemptId(), "para hangi denemeden geldiyse kayıt ona bakmalı");
    }

    @Test
    void oldAttemptSuccessWithLowerSequenceThanNewAttemptFailureIsStillApplied() {
        // Yeni denemenin reddi (21) işlendi; eski denemenin daha önce olmuş ama geç gelen başarısı (20).
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "FAILED", NEW, 21L));

        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 20L));

        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
    }

    @Test
    void oldAttemptSuccessWhileNewAttemptAlreadyPaidOpensSecondPaymentAlert() {
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "SUCCEEDED", NEW, 20L));

        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 21L));

        verify(extraPayments).record(any(), eq(PaymentAlert.Kind.SECOND_PAYMENT), anyString());
        assertEquals(NEW, payment.getAttemptId());
    }

    @Test
    void oldAttemptSuccessAfterOrderExpiredOpensLatePaymentAlert() {
        payment.setAttemptId(NEW);
        payment.setStatus(PaymentStatus.EXPIRED);
        payment.getOrder().setStatus(OrderStatus.PAYMENT_EXPIRED);

        handler.handle("m-1", event("m-1", "SUCCEEDED", OLD, 20L));

        verify(extraPayments).record(any(), eq(PaymentAlert.Kind.LATE_PAYMENT), anyString());
    }

    /**
     * KIRMIZI. Yeni deneme "doğrulanıyor"dayken (REVIEW) eski denemenin parası çekildi; sonra yeni
     * denemenin para çekilmediği netleşti (FAILED). Siparişin tek ödemesi eski denemedir, ama:
     * eski başarı SECOND_PAYMENT ("zaten ödenmişken ikinci ödeme") diye ayrılır, yeni denemenin reddi
     * siparişi PAYMENT_PENDING'e geri alır; süre dolunca stok bırakılır, para müşteride çekilmiş kalır.
     */
    @Test
    void onlyRealPaymentFromOldAttemptIsNotLostWhenNewAttemptUnderReviewFails() {
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "VERIFYING", NEW, 20L));
        assertEquals(PaymentStatus.REVIEW, payment.getStatus());

        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 21L));
        handler.handle("m-3", event("m-3", "FAILED", NEW, 22L));

        assertNotEquals(OrderStatus.PAYMENT_PENDING, payment.getOrder().getStatus(),
                "eski denemeden para çekildi; sipariş yeniden 'ödeme bekliyor'a düşüp süresi dolmamalı");
        assertEquals(PaymentStatus.PAID, payment.getStatus());
    }

    /**
     * KIRMIZI. lastEventSequence denemeler arasında ortak tutuluyor. Başka bir denemenin olayı (21)
     * sırayı yükseltince, AYNI denemenin kendisinden önce oluşmuş ama sonra teslim edilen sonucu (20)
     * "eski olay" sayılıp sessizce atlanıyor: yeni denemenin parası çekilmiş olsa da kayıt REVIEW'da kalır.
     */
    @Test
    void currentAttemptResultIsNotSkippedBecauseAnotherAttemptRaisedTheSequence() {
        payment.setAttemptId(NEW);
        handler.handle("m-1", event("m-1", "VERIFYING", NEW, 19L));
        handler.handle("m-2", event("m-2", "SUCCEEDED", OLD, 21L));    // SECOND_PAYMENT uyarısı

        handler.handle("m-3", event("m-3", "SUCCEEDED", NEW, 20L));    // yeni denemenin kesin sonucu, geç teslim

        assertEquals(PaymentStatus.PAID, payment.getStatus(),
                "yeni denemenin başarısı (20), yalnızca başka denemenin 21'i yüzünden atlanmamalı");
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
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
