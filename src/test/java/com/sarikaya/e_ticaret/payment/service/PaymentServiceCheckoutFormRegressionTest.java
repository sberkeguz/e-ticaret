package com.sarikaya.e_ticaret.payment.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.exception.PaymentServiceUnavailableException;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B3 sonrası Ödeme Formu dönüşünün regresyonu:
 *  - kayıt bulunan dönüş eskisi gibi tek işlemde, satır kilidi tutulurken iyzico-service'e gider;
 *    hata işlemi geri alır ve yukarı fırlar (müşteri "error" görür, durum değişmez);
 *  - kayıt bulunmayan dönüş "pending" döner, iyzico-service hatası/zaman aşımı yutulur, token loglanmaz.
 */
class PaymentServiceCheckoutFormRegressionTest {
    private static final UUID KNOWN = UUID.fromString("0b6c1f7e-1111-4222-8333-944455566677");
    private static final UUID UNKNOWN = UUID.fromString("0b6c1f7e-2222-4222-8333-944455566677");
    private static final String SECRET_TOKEN = "cf-token-SECRET-1234567890";

    private final OrderRepository orders = mock(OrderRepository.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final ProductRepository products = mock(ProductRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CartItemRepository cartItems = mock(CartItemRepository.class);
    private final IyzicoServiceClient iyzicoService = mock(IyzicoServiceClient.class);
    private final OutboxRelay outbox = mock(OutboxRelay.class);
    private final PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
    private final PaymentService service = new PaymentService(orders, payments, products, users, cartItems,
            iyzicoService, outbox, new TransactionTemplate(tm), null);

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger paymentLog = (Logger) LoggerFactory.getLogger(PaymentService.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        paymentLog.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        paymentLog.detachAppender(logs);
    }

    // ------------------------------------------------------------- kayıt bulunan dönüş (eski davranış)

    @Test
    void knownAttemptCallsIyzicoServiceWhileRowLockAndTransactionAreHeld() {
        Payment payment = pendingPayment();
        when(iyzicoService.completeCheckoutForm(KNOWN, SECRET_TOKEN)).thenReturn(result(KNOWN, "SUCCEEDED"));

        assertEquals("success", service.completeCheckoutForm(KNOWN.toString(), SECRET_TOKEN));

        InOrder order = inOrder(tm, payments, iyzicoService);
        order.verify(tm).getTransaction(any());
        order.verify(payments).findByAttemptIdForUpdate(KNOWN);
        order.verify(iyzicoService).completeCheckoutForm(KNOWN, SECRET_TOKEN);
        order.verify(tm).commit(any());
        verify(tm, times(1)).getTransaction(any());
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
        assertEquals("iyzico-pay-1", payment.getToken());
    }

    @Test
    void knownAttemptServiceFailureRollsBackAndIsNotTurnedIntoPending() {
        Payment payment = pendingPayment();
        when(iyzicoService.completeCheckoutForm(KNOWN, SECRET_TOKEN)).thenThrow(new PaymentServiceUnavailableException());

        assertThrows(PaymentServiceUnavailableException.class,
                () -> service.completeCheckoutForm(KNOWN.toString(), SECRET_TOKEN));

        verify(tm).rollback(any());
        verify(tm, never()).commit(any());
        // Bilinen deneme için ikinci (yönlendirme) çağrısı yapılmamalı.
        verify(iyzicoService, times(1)).completeCheckoutForm(KNOWN, SECRET_TOKEN);
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals(OrderStatus.PAYMENT_PENDING, payment.getOrder().getStatus());
    }

    @Test
    void knownAttemptAlreadyCompletedAnswersWithoutCallingIyzicoService() {
        Payment payment = pendingPayment();
        payment.setStatus(PaymentStatus.PAID);

        assertEquals("success", service.completeCheckoutForm(KNOWN.toString(), SECRET_TOKEN));

        verifyNoInteractions(iyzicoService);
    }

    @Test
    void knownAttemptDeclinedKeepsOrderPendingAndCommits() {
        Payment payment = pendingPayment();
        when(iyzicoService.completeCheckoutForm(KNOWN, SECRET_TOKEN)).thenReturn(result(KNOWN, "FAILED"));

        assertEquals("declined", service.completeCheckoutForm(KNOWN.toString(), SECRET_TOKEN));

        verify(tm).commit(any());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals(OrderStatus.PAYMENT_PENDING, payment.getOrder().getStatus());
    }

    // ------------------------------------------------------------- kayıt bulunmayan (yerine yenisi gelmiş) dönüş

    @Test
    void unknownAttemptRejectedByServiceStillShowsPendingAndChangesNothing() {
        when(iyzicoService.forwardSupersededCheckoutForm(UNKNOWN, SECRET_TOKEN))
                .thenThrow(new BadRequestException("callback rejected"));

        assertEquals("pending", service.completeCheckoutForm(UNKNOWN.toString(), SECRET_TOKEN));

        verifyNoInteractions(orders, products, users, cartItems, outbox);
    }

    @Test
    void unknownAttemptWhoseServiceAnswerIsDeclinedOrReviewStillShowsPending() {
        when(iyzicoService.forwardSupersededCheckoutForm(UNKNOWN, SECRET_TOKEN)).thenReturn(result(UNKNOWN, "FAILED"));
        assertEquals("pending", service.completeCheckoutForm(UNKNOWN.toString(), SECRET_TOKEN));

        when(iyzicoService.forwardSupersededCheckoutForm(UNKNOWN, SECRET_TOKEN)).thenReturn(result(UNKNOWN, "VERIFYING"));
        assertEquals("pending", service.completeCheckoutForm(UNKNOWN.toString(), SECRET_TOKEN));
    }

    @Test
    void unknownAttemptFailureLogNeverContainsTheToken() {
        // Hata mesajı token'ı yansıtsa bile log yalnızca deneme numarası ve hata türünü yazmalı.
        when(iyzicoService.forwardSupersededCheckoutForm(UNKNOWN, SECRET_TOKEN))
                .thenThrow(new IllegalStateException("upstream said bad token " + SECRET_TOKEN));

        assertEquals("pending", service.completeCheckoutForm(UNKNOWN.toString(), SECRET_TOKEN));

        assertFalse(logs.list.isEmpty(), "iletilemeyen dönüş loglanmalı");
        assertTrue(logs.list.stream().noneMatch(e -> e.getFormattedMessage().contains(SECRET_TOKEN)
                        || (e.getThrowableProxy() != null && String.valueOf(e.getThrowableProxy().getMessage()).contains(SECRET_TOKEN))),
                "token loga yazılmamalı");
        assertTrue(logs.list.stream().anyMatch(e -> e.getFormattedMessage().contains(UNKNOWN.toString())));
    }

    @Test
    void nullOrBlankTokenIsRejectedBeforeAnyLookupOrForwarding() {
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(UNKNOWN.toString(), null));
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(UNKNOWN.toString(), ""));
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(null, SECRET_TOKEN));

        verifyNoInteractions(payments, iyzicoService, tm);
    }

    private Payment pendingPayment() {
        User user = User.builder().id(7L).username("buyer").build();
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        Order order = new Order();
        order.setId(42L);
        order.setUser(user);
        Payment payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.setAttemptId(KNOWN);
        when(payments.findByAttemptIdForUpdate(KNOWN)).thenReturn(Optional.of(payment));
        return payment;
    }

    private static IyzicoServiceClient.AttemptResult result(UUID attempt, String status) {
        return new IyzicoServiceClient.AttemptResult(attempt, 42L, status, "iyzico-pay-1", null, "t", null, null);
    }
}
