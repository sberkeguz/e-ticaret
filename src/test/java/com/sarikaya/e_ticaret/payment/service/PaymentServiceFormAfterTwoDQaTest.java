package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderItem;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.dto.PayOrderRequest;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * QA (3. tur): kuyrukla giden 2D isteği reddedildikten sonra aynı sipariş iyzico Ödeme Formu ile ödenmek
 * isteniyor ("Siparişlerim → Öde", kart girilmeden). lastAttemptStatus 2D denemesinin "FAILED" değerinde
 * kalırsa, form denemesi kuyruklu 2D sanılır: süre dolumu iyzico-service'e sormaz.
 */
class PaymentServiceFormAfterTwoDQaTest {
    private static final UUID TWO_D = UUID.fromString("0b6c1f7e-2d2d-4222-8333-944455566677");
    private static final UUID FORM = UUID.fromString("0b6c1f7e-f0f0-4222-8333-944455566677");

    private final OrderRepository orders = mock(OrderRepository.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final ProductRepository products = mock(ProductRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CartItemRepository cartItems = mock(CartItemRepository.class);
    private final IyzicoServiceClient iyzicoService = mock(IyzicoServiceClient.class);
    private final PaymentService service = new PaymentService(orders, payments, products, users, cartItems,
            iyzicoService, mock(OutboxRelay.class), new TransactionTemplate(mock(PlatformTransactionManager.class)), null);

    /**
     * KIRMIZI. Adımlar: 2D reddedildi (PaymentFailed: lastAttemptStatus=FAILED, rezervasyon yeniden başladı)
     * → müşteri aynı siparişi kartsız (Ödeme Formu) öder, iyzico formu açık (AWAITING_3DS) → 2 dakikalık
     * rezervasyon dolar, süre dolumu çalışır.
     * Beklenen: form denemesi iyzico-service'e sorulur, AWAITING_3DS olduğu için sipariş düşürülmez
     * (form yolunun normal davranışı; müşteri formda ödeme yapabilir).
     * Gerçekleşen: lastAttemptStatus hâlâ 2D denemesinin "FAILED"i; currentAttemptStatus servise sormadan
     * FAILED döner, sipariş müşteri formdayken EXPIRED olur ve stok bırakılır. Müşteri formu tamamlarsa para
     * çekilir; dönüş backend'de "expired" görür, para geç ödeme uyarısına düşer.
     */
    @Test
    void formStartedAfterRejectedTwoDIsNotExpiredWhileCustomerIsOnTheForm() {
        Payment payment = pendingPaymentAfterRejectedTwoD();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(iyzicoService.startPayment(any(), any(), anyBoolean())).thenReturn(new IyzicoServiceClient.AttemptResult(
                FORM, 42L, "AWAITING_3DS", null, null, "t", null, "<div id=\"iyzipay-checkout-form\"></div>"));

        var response = service.payExistingOrder("buyer", 42L,
                new PayOrderRequest("buyer@example.com", "11111111110", false, null), "127.0.0.1",
                "6f1c2a8e-3b4d-4c5e-9f00-112233445566");
        assertEquals("form", response.result());
        assertEquals(FORM, payment.getAttemptId());

        // Müşteri formu doldururken 2 dakikalık rezervasyon doldu.
        payment.setReservationStartedAt(Instant.now().minus(Duration.ofMinutes(3)));
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(payment));
        when(iyzicoService.getAttempt(FORM)).thenReturn(new IyzicoServiceClient.AttemptResult(
                FORM, 42L, "AWAITING_3DS", null, null, "t", null, null));
        Product product = new Product();
        product.setId(4L);
        product.setStock(3);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));

        int expired = service.expireReservations();

        assertEquals(0, expired, "iyzico formu açıkken sipariş düşürülmemeli");
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals(OrderStatus.PAYMENT_PENDING, payment.getOrder().getStatus());
    }

    /**
     * KIRMIZI (aynı kök neden). Form denemesi sürerken müşterinin "ödemem ne oldu?" sorgusu eski 2D
     * reddini ("declined", eski sebep) döner; iyzico-service'e sorulmaz.
     */
    @Test
    void statusQueryForFormStartedAfterRejectedTwoDAsksIyzicoServiceNotTheOldRejection() {
        Payment payment = pendingPaymentAfterRejectedTwoD();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(iyzicoService.startPayment(any(), any(), anyBoolean())).thenReturn(new IyzicoServiceClient.AttemptResult(
                FORM, 42L, "AWAITING_3DS", null, null, "t", null, "<div></div>"));
        service.payExistingOrder("buyer", 42L, new PayOrderRequest("buyer@example.com", "11111111110", false, null),
                "127.0.0.1", "6f1c2a8e-3b4d-4c5e-9f00-112233445566");
        when(iyzicoService.getAttempt(FORM)).thenReturn(new IyzicoServiceClient.AttemptResult(
                FORM, 42L, "AWAITING_3DS", null, null, "t", null, null));

        var status = service.paymentStatus("buyer", 42L);

        assertEquals("pending", status.result(), "form denemesinin durumu sorulmalı, eski 2D reddi gösterilmemeli");
    }

    private static Payment pendingPaymentAfterRejectedTwoD() {
        User user = User.builder().id(7L).username("buyer").build();
        Order order = new Order();
        order.setId(42L);
        order.setUser(user);
        order.setFirstName("Test");
        order.setLastName("Buyer");
        order.setPhone("05551234567");
        order.setCity("Istanbul");
        order.setDistrict("Kadikoy");
        order.setNeighborhood("Moda");
        order.setAddress("Test adres");
        order.setTotal(new BigDecimal("25.00"));
        order.setStatus(OrderStatus.PAYMENT_PENDING);
        OrderItem item = new OrderItem();
        item.setOrder(order);
        item.setProductId(4L);
        item.setProductName("Armut");
        item.setPrice(new BigDecimal("12.50"));
        item.setQuantity(2);
        order.getItems().add(item);
        Payment payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.startAttempt(TWO_D);
        // PaymentEventHandler 2D reddini böyle işler (lastAttemptStatus=FAILED, sebep, rezervasyon yeniden).
        payment.setLastAttemptStatus("FAILED");
        payment.setFailureReason("Kart limiti yetersiz");
        payment.setChargeDeadline(Instant.now().minus(Duration.ofMinutes(1)));
        payment.setReservationStartedAt(Instant.now());
        return payment;
    }
}
