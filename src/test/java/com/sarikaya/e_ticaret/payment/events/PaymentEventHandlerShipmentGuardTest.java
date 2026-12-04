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
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Değişmez: kargo gönderisi (order_shipments satırı) olan siparişin durumunu uzlaştırma asla geri almaz.
 * Ödeme tarafı değişirse (kayıt başka duruma geçecekse) kayıt ve sipariş olduğu gibi kalır; parası
 * çekilmiş ama siparişe sayılmayan her deneme admin uyarısıyla bildirilir. Para otomatik iade edilmez.
 */
class PaymentEventHandlerShipmentGuardTest {
    private static final UUID OLD = UUID.fromString("0b6c1f7e-aaaa-4222-8333-944455566677");
    private static final UUID NEW = UUID.fromString("0b6c1f7e-bbbb-4222-8333-944455566677");

    private final ProcessedMessages processed = mock(ProcessedMessages.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CartItemRepository cartItems = mock(CartItemRepository.class);
    private final ExtraPaymentAlerts extraPayments = mock(ExtraPaymentAlerts.class);
    private final PaymentService paymentService = new PaymentService(
            mock(OrderRepository.class), payments, mock(ProductRepository.class), users,
            cartItems, mock(IyzicoServiceClient.class), mock(OutboxRelay.class),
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
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(payments.hasShipment(42L)).thenReturn(true);
    }

    @Test
    void paidShippedOrderStaysShippedAndSecondSuccessIsAlerted() {
        payment.setAttemptId(OLD);
        payment.setStatus(PaymentStatus.PAID);
        payment.getOrder().setStatus(OrderStatus.SHIPPED);

        handler.handle("m-1", event("m-1", "SUCCEEDED", OLD, 10L));
        handler.handle("m-2", event("m-2", "SUCCEEDED", NEW, 11L));

        assertEquals(OrderStatus.SHIPPED, payment.getOrder().getStatus());
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OLD, payment.getAttemptId());
        verify(extraPayments, times(1)).record(argThat(d -> NEW.equals(d.attemptId())),
                eq(PaymentAlert.Kind.SECOND_PAYMENT), anyString());
    }

    @Test
    void reviewFailureOfShippedOrderDoesNotPullItBackToPaymentPending() {
        // Eski veri: sipariş kargoda ama ödeme kaydı incelemede. Ret gelse de sipariş geri alınmaz.
        payment.setAttemptId(NEW);
        payment.setStatus(PaymentStatus.REVIEW);
        payment.getOrder().setStatus(OrderStatus.SHIPPED);

        handler.handle("m-1", event("m-1", "FAILED", NEW, 12L));

        assertEquals(OrderStatus.SHIPPED, payment.getOrder().getStatus());
        assertEquals(PaymentStatus.REVIEW, payment.getStatus(),
                "kayıt PENDING'e düşerse süre dolumu kargodaki siparişi düşürebilir");
    }

    @Test
    void successOnShippedOrderWithPendingRecordDoesNotMoveOrderBackToPreparing() {
        payment.setAttemptId(NEW);
        payment.setStatus(PaymentStatus.PENDING);
        payment.getOrder().setStatus(OrderStatus.DELIVERED);

        handler.handle("m-1", event("m-1", "SUCCEEDED", NEW, 12L));

        assertEquals(OrderStatus.DELIVERED, payment.getOrder().getStatus());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verify(cartItems, never()).deleteAll(any());
        verify(extraPayments, times(1)).record(argThat(d -> NEW.equals(d.attemptId())),
                eq(PaymentAlert.Kind.SECOND_PAYMENT), contains("kargo"));
    }

    @Test
    void withoutShipmentTheSameSuccessPaysTheOrderAsUsual() {
        when(payments.hasShipment(42L)).thenReturn(false);
        payment.setAttemptId(NEW);
        payment.setStatus(PaymentStatus.PENDING);
        payment.getOrder().setStatus(OrderStatus.PAYMENT_PENDING);

        handler.handle("m-1", event("m-1", "SUCCEEDED", NEW, 12L));

        assertEquals(OrderStatus.PREPARING, payment.getOrder().getStatus());
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        verify(extraPayments, never()).record(any(), any(), anyString());
    }

    private static PaymentEvent event(String messageId, String status, UUID attemptId, Long sequence) {
        String type = switch (status) {
            case "SUCCEEDED" -> "PaymentSucceeded";
            case "FAILED" -> "PaymentFailed";
            default -> "PaymentVerifying";
        };
        return new PaymentEvent(messageId, type, 1, "2026-11-12T10:00:00Z", "t".repeat(32),
                new PaymentEvent.Data(attemptId, 42L, status, new BigDecimal("25.00"), "TRY", false,
                        "iyzico-" + attemptId.toString().substring(9, 13), "FAILED".equals(status) ? "cancelled" : null),
                sequence);
    }
}
