package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.cart.entity.CartItem;
import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.exception.PaymentServiceUnavailableException;
import com.sarikaya.e_ticaret.exception.ResourceNotFoundException;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderItem;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.dto.CheckoutRequest;
import com.sarikaya.e_ticaret.payment.dto.PayOrderRequest;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PaymentServiceTest {
    private final OrderRepository orders = mock(OrderRepository.class);
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final ProductRepository products = mock(ProductRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CartItemRepository cartItems = mock(CartItemRepository.class);
    private final IyzicoServiceClient iyzicoService = mock(IyzicoServiceClient.class);
    private final OutboxRelay outbox = mock(OutboxRelay.class);
    /** Sahte işlem yöneticisi: işlemin ne zaman açılıp kaydedildiğini sınamak için. */
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final PaymentService service = new PaymentService(orders, payments, products, users, cartItems, iyzicoService, outbox,
            new TransactionTemplate(transactionManager), null);

    private static final String KEY = "6f1c2a8e-3b4d-4c5e-9f00-112233445566";
    private static final UUID ATTEMPT = UUID.fromString("0b6c1f7e-1111-4222-8333-944455566677");

    @Test
    void twoDCheckoutGoesToOutboxWithoutCallingIyzicoService() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        Product product = product(5, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        mockOrderSave();

        var response = service.initialize("buyer", request(2, false), "127.0.0.1", KEY);

        assertEquals("processing", response.result());
        assertEquals(42L, response.orderId());
        assertEquals(3, product.getStock());
        verify(payments).save(argThat(payment -> PaymentStatus.PENDING == payment.getStatus()
                && "REQUESTED".equals(payment.getLastAttemptStatus()) && payment.getAttemptId() != null
                && payment.getChargeDeadline() != null && payment.getChargeDeadline().isAfter(Instant.now())));
        verify(outbox).enqueue(eq(PaymentEventTopology.EXCHANGE), eq(PaymentEventTopology.CHARGE_ROUTING_KEY),
                eq("ChargeRequested"), argThat(payload -> payload instanceof PaymentService.ChargeRequested command
                        && ("u7-" + KEY).equals(command.idempotencyKey())
                        && command.request().orderId() == 42L
                        && command.request().amount().compareTo(new BigDecimal("25.00")) == 0
                        && command.request().items().getFirst().price().compareTo(new BigDecimal("25.00")) == 0
                        && "5528790000000008".equals(command.request().card().number())
                        && !command.request().threeDS()));
        // Backend iyzico-service'e istek atmaz; sepet sonuç gelene kadar silinmez.
        verifyNoInteractions(iyzicoService);
        verify(cartItems, never()).deleteAll(any());
    }

    @Test
    void checkoutFitsOtherCartsToRemainingStock() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        Product product = product(5, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        mockOrderSave();

        service.initialize("buyer", request(2, false), "127.0.0.1", KEY);

        // Kalan stok 3: başkalarının sepetindeki fazla adet 3'e iner; alıcının sepetine dokunulmaz.
        verify(cartItems).fitToStock(4L, 3, 7L);
    }

    @Test
    void declinedCardThrowsSoOrderAndStockReservationRollBack() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        Product product = product(5, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        mockOrderSave();
        when(iyzicoService.startPayment(any(), any(), anyBoolean())).thenReturn(new IyzicoServiceClient.AttemptResult(
                ATTEMPT, 42L, "FAILED", null, "Kart limiti yetersiz", "t", null, null));

        BadRequestException error = assertThrows(BadRequestException.class,
                () -> service.initialize("buyer", request(2, true), "127.0.0.1", KEY));
        assertEquals("3D Secure doğrulaması başlatılamadı: Kart limiti yetersiz", error.getMessage());
        verify(cartItems, never()).deleteAll(any());
    }

    @Test
    void uncertainPaymentPutsOrderUnderReview() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        Product product = product(5, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        mockOrderSave();
        when(iyzicoService.startPayment(any(), any(), anyBoolean())).thenReturn(result("VERIFYING"));

        var response = service.initialize("buyer", request(2, true), "127.0.0.1", KEY);

        assertEquals("review", response.result());
        verify(payments).save(argThat(payment -> PaymentStatus.REVIEW == payment.getStatus()));
    }

    @Test
    void checkoutWithThreeDSReturnsBankPageAndKeepsPaymentPending() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        Product product = product(5, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        mockOrderSave();
        when(iyzicoService.startPayment(any(), any(), anyBoolean())).thenReturn(new IyzicoServiceClient.AttemptResult(
                ATTEMPT, 42L, "AWAITING_3DS", "iyzico-payment-1", null, "t", "<html>bank</html>", null));

        var response = service.initialize("buyer", request(2, true), "127.0.0.1", KEY);

        assertEquals("threeds", response.result());
        assertEquals("<html>bank</html>", response.threeDSHtmlContent());
        assertEquals(3, product.getStock());
        verify(payments).save(argThat(payment -> PaymentStatus.PENDING == payment.getStatus()
                && "iyzico-payment-1".equals(payment.getToken()) && ATTEMPT.equals(payment.getAttemptId())));
    }

    @Test
    void invalidIdempotencyKeyIsRejectedBeforeAnything() {
        assertThrows(BadRequestException.class,
                () -> service.initialize("buyer", request(1, false), "127.0.0.1", "kisa"));
        verifyNoInteractions(users, products, orders, payments, iyzicoService);
    }

    @Test
    void queuedTwoDStatusComesFromEventsWithoutAskingIyzicoService() {
        Payment payment = queuedPayment(Instant.now().plusSeconds(50));
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));

        assertEquals("processing", service.paymentStatus("buyer", 42L).result());

        // PaymentFailed olayı geldi (PaymentEventHandler kaydeder)
        payment.setLastAttemptStatus("FAILED");
        payment.setFailureReason("Kart limiti yetersiz");
        var status = service.paymentStatus("buyer", 42L);

        assertEquals("declined", status.result());
        assertEquals("Kart limiti yetersiz", status.message());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verifyNoInteractions(iyzicoService);
    }

    @Test
    void cannotCancelOrRetryWhileQueuedRequestIsPending() {
        Payment payment = queuedPayment(Instant.now().plusSeconds(50));
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));

        BadRequestException error = assertThrows(BadRequestException.class, () -> service.cancelPendingOrder("buyer", 42L));
        assertTrue(error.getMessage().contains("işleniyor"));
        assertThrows(BadRequestException.class, () -> service.payExistingOrder("buyer", 42L,
                new PayOrderRequest("buyer@example.com", "12345678901", false, card()), "127.0.0.1", KEY));
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verifyNoInteractions(iyzicoService, products, outbox);
    }

    @Test
    void queuedRequestWithoutResultIsNeverAssumedFailedEvenLongAfterDeadline() {
        // Sonuç olayı gecikti (ör. RabbitMQ kapalı): para çekilmiş olabilir. Sipariş düşürülmez,
        // ekran "işleniyor" der, iptal ve yeni istek engellenir; karar olay gelince verilir.
        Payment payment = queuedPayment(Instant.now().minus(Duration.ofHours(2)));
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(payment));
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));

        assertEquals(0, service.expireReservations());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals("processing", service.paymentStatus("buyer", 42L).result());
        assertThrows(BadRequestException.class, () -> service.cancelPendingOrder("buyer", 42L));
        assertThrows(BadRequestException.class, () -> service.payExistingOrder("buyer", 42L,
                new PayOrderRequest("buyer@example.com", "12345678901", false, card()), "127.0.0.1", KEY));
        verifyNoInteractions(iyzicoService, products, outbox);
    }

    @Test
    void queuedRequestThatFailedLetsOrderExpire() {
        Payment payment = queuedPayment(Instant.now().minusSeconds(600));
        payment.setLastAttemptStatus("FAILED");
        Product product = product(2, "12.50");
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(payment));
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));

        assertEquals(1, service.expireReservations());
        assertEquals(PaymentStatus.EXPIRED, payment.getStatus());
        assertEquals(4, product.getStock());
        verifyNoInteractions(iyzicoService);
    }

    @Test
    void checkoutWithoutCardOpensIyzicoFormAndSendsNoCardData() {
        // Kart bilgisi yoksa iyzico Ödeme Formu: kart bize hiç gelmez, servise de gitmez.
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        Product product = product(5, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        mockOrderSave();
        when(iyzicoService.startPayment(any(), any(), anyBoolean())).thenReturn(new IyzicoServiceClient.AttemptResult(
                ATTEMPT, 42L, "AWAITING_3DS", null, null, "t", null, "<div id=\"iyzipay-checkout-form\"></div>"));

        var response = service.initialize("buyer", formRequest(2), "127.0.0.1", KEY);

        assertEquals("form", response.result());
        assertEquals("<div id=\"iyzipay-checkout-form\"></div>", response.checkoutFormContent());
        assertEquals(42L, response.orderId());
        verify(iyzicoService).startPayment(any(), argThat(start -> start.card() == null
                && "checkout-form".equals(start.mode())), eq(false));
        verify(payments).save(argThat(payment -> PaymentStatus.PENDING == payment.getStatus() && ATTEMPT.equals(payment.getAttemptId())));
    }

    @Test
    void checkoutFormCallbackCompletesPayment() {
        Payment payment = pendingPayment();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.completeCheckoutForm(ATTEMPT, "form-token")).thenReturn(result("SUCCEEDED"));

        assertEquals("success", service.completeCheckoutForm(ATTEMPT.toString(), "form-token"));
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals("iyzico-payment-1", payment.getToken());
    }

    @Test
    void declinedCheckoutFormKeepsOrderPendingForRetry() {
        Payment payment = pendingPayment();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(iyzicoService.completeCheckoutForm(ATTEMPT, "form-token")).thenReturn(result("FAILED"));

        assertEquals("declined", service.completeCheckoutForm(ATTEMPT.toString(), "form-token"));
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
    }

    @Test
    void checkoutFormCallbackWithBadAttemptOrTokenIsRejected() {
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm("uydurma", "form-token"));
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(ATTEMPT.toString(), " "));
        verifyNoInteractions(iyzicoService);
    }

    @Test
    void supersededCheckoutFormIsForwardedAndShowsPending() {
        // Müşteri formu açık bırakıp yeni deneme başlatmış: eski denemenin kaydı artık yok.
        UUID oldAttempt = UUID.fromString("0b6c1f7e-2222-4222-8333-944455566677");
        when(iyzicoService.forwardSupersededCheckoutForm(oldAttempt, "old-token")).thenReturn(result("SUCCEEDED"));

        assertEquals("pending", service.completeCheckoutForm(oldAttempt.toString(), "old-token"));

        verify(iyzicoService, times(1)).forwardSupersededCheckoutForm(oldAttempt, "old-token");
        verify(payments).findByAttemptIdForUpdate(oldAttempt);
        verifyNoMoreInteractions(payments);
        verifyNoInteractions(orders, products, users, cartItems, outbox);
    }

    @Test
    void supersededCheckoutFormIsForwardedOnlyAfterTheLookupTransactionEnds() {
        // Kayıt arayan (kilitli) işlem kaydedilip bağlantı bırakıldıktan sonra HTTP çağrısı yapılır.
        UUID oldAttempt = UUID.fromString("0b6c1f7e-2222-4222-8333-944455566677");
        when(iyzicoService.forwardSupersededCheckoutForm(oldAttempt, "old-token")).thenReturn(result("SUCCEEDED"));

        service.completeCheckoutForm(oldAttempt.toString(), "old-token");

        InOrder order = inOrder(transactionManager, payments, iyzicoService);
        order.verify(transactionManager).getTransaction(any());
        order.verify(payments).findByAttemptIdForUpdate(oldAttempt);
        order.verify(transactionManager).commit(any());
        order.verify(iyzicoService).forwardSupersededCheckoutForm(oldAttempt, "old-token");
    }

    @Test
    void supersededCheckoutFormStillShowsPendingWhenServiceFails() {
        UUID oldAttempt = UUID.fromString("0b6c1f7e-2222-4222-8333-944455566677");
        when(iyzicoService.forwardSupersededCheckoutForm(oldAttempt, "old-token"))
                .thenThrow(new PaymentServiceUnavailableException());

        assertEquals("pending", service.completeCheckoutForm(oldAttempt.toString(), "old-token"));

        verify(iyzicoService, times(1)).forwardSupersededCheckoutForm(oldAttempt, "old-token");
        verify(payments).findByAttemptIdForUpdate(oldAttempt);
        verifyNoMoreInteractions(payments);
        verifyNoInteractions(orders, products, users, cartItems, outbox);
    }

    @Test
    void threeDSCallbackCompletesPayment() {
        Payment payment = pendingPayment();
        Order order = payment.getOrder();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(order.getUser()));
        CartItem cartItem = new CartItem();
        when(cartItems.findByUser_IdOrderByIdAsc(7L)).thenReturn(List.of(cartItem));
        when(iyzicoService.completeThreeDS(eq(ATTEMPT), any())).thenReturn(result("SUCCEEDED"));

        String outcome = service.completeThreeDS(callback("success", "1"));

        assertEquals("success", outcome);
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        assertEquals(OrderStatus.PREPARING, order.getStatus());
        verify(cartItems).deleteAll(List.of(cartItem));

        // İkinci dönüş IyzicoService'e hiç gitmez.
        assertEquals("success", service.completeThreeDS(callback("success", "1")));
        verify(iyzicoService, times(1)).completeThreeDS(any(), any());
    }

    @Test
    void threeDSCallbackWithUncertainResultMovesOrderToReview() {
        Payment payment = pendingPayment();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.completeThreeDS(eq(ATTEMPT), any())).thenReturn(result("VERIFYING"));

        assertEquals("review", service.completeThreeDS(callback("success", "1")));
        assertEquals(PaymentStatus.REVIEW, payment.getStatus());
        verifyNoInteractions(products);
    }

    @Test
    void failedBankVerificationLeavesOrderPendingWithoutCharging() {
        Payment payment = pendingPayment();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(iyzicoService.completeThreeDS(eq(ATTEMPT), any())).thenReturn(result("FAILED"));

        assertEquals("declined", service.completeThreeDS(callback("failure", "0")));
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verifyNoInteractions(products);
    }

    @Test
    void callbackForExpiredOrderIsNotForwarded() {
        Payment payment = pendingPayment();
        payment.setStatus(PaymentStatus.EXPIRED);
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));

        assertEquals("failed", service.completeThreeDS(callback("success", "1")));
        verifyNoInteractions(iyzicoService);
    }

    @Test
    void callbackWithMalformedConversationIdIsRejected() {
        assertThrows(BadRequestException.class, () -> service.completeThreeDS(
                new IyzicoServiceClient.ThreeDSCallback("success", "iyzico-payment-1", "data", "42", "1", null)));
        verifyNoInteractions(iyzicoService);
    }

    @Test
    void payExistingOrderChargesPendingOrder() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("FAILED")); // önceki (3D) deneme bitmiş
        when(payments.save(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        var response = service.payExistingOrder("buyer", 42L,
                new PayOrderRequest("buyer@example.com", "12345678901", false, card()), "127.0.0.1", KEY);

        assertEquals("processing", response.result());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals("REQUESTED", payment.getLastAttemptStatus());
        verify(outbox).enqueue(any(), eq(PaymentEventTopology.CHARGE_ROUTING_KEY), any(), any());
        verify(iyzicoService, never()).startPayment(any(), any(), anyBoolean());
    }

    @Test
    void cancelPendingOrderReleasesStock() {
        Payment payment = pendingPayment();
        Product product = product(2, "12.50");
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("AWAITING_3DS"));

        service.cancelPendingOrder("buyer", 42L);

        assertEquals(4, product.getStock());
        assertEquals(PaymentStatus.CANCELLED, payment.getStatus());
        assertEquals(OrderStatus.CANCELLED, payment.getOrder().getStatus());
    }

    @Test
    void cannotCancelWhileChargeIsInFlight() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("SENT"));

        BadRequestException error = assertThrows(BadRequestException.class, () -> service.cancelPendingOrder("buyer", 42L));
        assertTrue(error.getMessage().contains("işleniyor"));
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verifyNoInteractions(products);
    }

    @Test
    void cannotCancelWhenPaymentServiceIsUnreachable() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(iyzicoService.getAttempt(ATTEMPT)).thenThrow(new RuntimeException("kapalı"));

        assertThrows(PaymentServiceUnavailableException.class, () -> service.cancelPendingOrder("buyer", 42L));
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
    }

    @Test
    void cannotCancelSomeoneElsesOrder() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));

        assertThrows(ResourceNotFoundException.class, () -> service.cancelPendingOrder("intruder", 42L));
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verifyNoInteractions(products);
    }

    @Test
    void initializeRejectsInsufficientStockWithoutCallingIyzico() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        Product product = product(1, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));

        BadRequestException error = assertThrows(BadRequestException.class,
                () -> service.initialize("buyer", request(2, false), "127.0.0.1", KEY));
        assertEquals("Armut için yeterli stok yok (kalan: 1).", error.getMessage());
        verifyNoInteractions(iyzicoService);
        assertEquals(1, product.getStock());
        verifyNoInteractions(orders);
    }

    @Test
    void initializeRejectsAnotherPendingPaymentBeforeContactingProvider() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        when(payments.existsByOrder_User_IdAndStatusIn(7L, List.of(PaymentStatus.PENDING))).thenReturn(true);
        BadRequestException error = assertThrows(BadRequestException.class,
                () -> service.initialize("buyer", request(1, false), "127.0.0.1", KEY));
        assertTrue(error.getMessage().contains("devam eden bir ödeme"));
        verifyNoInteractions(iyzicoService);
        verifyNoInteractions(orders, products, cartItems);
    }

    @Test
    void initializeRejectsStaleCartBeforeContactingProvider() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        when(cartItems.findByUser_IdOrderByIdAsc(7L)).thenReturn(List.of());
        BadRequestException error = assertThrows(BadRequestException.class,
                () -> service.initialize("buyer", request(1, false), "127.0.0.1", KEY));
        assertTrue(error.getMessage().contains("Sepetiniz değişti"));
        verifyNoInteractions(iyzicoService);
        verifyNoInteractions(orders, products);
    }

    @Test
    void expireReservationsReleasesStockAndMarksOrderExpired() {
        Payment payment = pendingPayment();
        Order order = payment.getOrder();
        Product product = product(2, "12.50");
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(
                eq(PaymentStatus.PENDING), any())).thenReturn(List.of(payment));
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("FAILED"));

        assertEquals(1, service.expireReservations());
        assertEquals(4, product.getStock());
        assertEquals(PaymentStatus.EXPIRED, payment.getStatus());
        assertEquals(OrderStatus.PAYMENT_EXPIRED, order.getStatus());
    }

    @Test
    void threeDSCheckoutStaysSynchronous() {
        User user = buyer();
        when(users.findByUsernameForUpdate("buyer")).thenReturn(Optional.of(user));
        Product product = product(5, "12.50");
        mockCart(user, product, 2);
        when(products.findByIdForUpdate(4L)).thenReturn(Optional.of(product));
        mockOrderSave();
        when(iyzicoService.startPayment(any(), any(), eq(false))).thenReturn(new IyzicoServiceClient.AttemptResult(
                ATTEMPT, 42L, "AWAITING_3DS", "iyzico-payment-1", null, "t", "<html>bank</html>", null));

        assertEquals("threeds", service.initialize("buyer", request(2, true), "127.0.0.1", KEY).result());
    }

    @Test
    void statusReportsDeclineWithReasonAndKeepsOrderPending() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(new IyzicoServiceClient.AttemptResult(
                ATTEMPT, 42L, "FAILED", null, "Kart limiti yetersiz", "t", null, null));

        var status = service.paymentStatus("buyer", 42L);

        assertEquals("declined", status.result());
        assertEquals("Kart limiti yetersiz", status.message());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
    }

    @Test
    void statusCompletesOrderWhenEventIsLate() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("SUCCEEDED"));

        assertEquals("success", service.paymentStatus("buyer", 42L).result());
        assertEquals(PaymentStatus.PAID, payment.getStatus());
    }

    @Test
    void statusWhileProviderIsWorkingIsProcessing() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("SENT"));

        assertEquals("processing", service.paymentStatus("buyer", 42L).result());
    }

    @Test
    void statusOfSomeoneElsesOrderIsNotFound() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));

        assertThrows(ResourceNotFoundException.class, () -> service.paymentStatus("intruder", 42L));
        verifyNoInteractions(iyzicoService);
    }

    @Test
    void expiryWaitsWhileChargeIsInFlightOrServiceIsUnreachable() {
        Payment inFlight = pendingPayment();
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(inFlight));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("SENT"));

        assertEquals(0, service.expireReservations());
        assertEquals(PaymentStatus.PENDING, inFlight.getStatus());

        when(iyzicoService.getAttempt(ATTEMPT)).thenThrow(new RuntimeException("servis kapalı"));
        assertEquals(0, service.expireReservations());
        assertEquals(PaymentStatus.PENDING, inFlight.getStatus());
        verifyNoInteractions(products);
    }

    @Test
    void expiryWaitsWhileCustomerIsOnIyzicoFormOrBankPage() {
        // Müşteri formu dolduruyor/SMS onaylıyor: sipariş düşerse para yine de çekilebilirdi (geç ödeme).
        Payment payment = pendingPayment();
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(payment));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("AWAITING_3DS"));

        assertEquals(0, service.expireReservations());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verifyNoInteractions(products);
    }

    @Test
    void expiryCompletesOrderInsteadWhenMoneyWasTaken() {
        Payment payment = pendingPayment();
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("SUCCEEDED"));

        assertEquals(0, service.expireReservations());
        assertEquals(PaymentStatus.PAID, payment.getStatus());
        verifyNoInteractions(products);
    }

    // Senkron yollar (3D/Form dönüşü, durum sorgusu, süre dolumu) denemenin sonucunu
    // payment_attempt_outcomes'a yazar; olayla gelen sonuçla aynı tabloda buluşur.

    @Test
    void newTwoDAttemptBecomesTheStartedAttempt() {
        Payment payment = pendingPayment();
        payment.setStartedAttemptId(ATTEMPT);
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("FAILED"));
        when(payments.save(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.payExistingOrder("buyer", 42L,
                new PayOrderRequest("buyer@example.com", "12345678901", false, card()), "127.0.0.1", KEY);

        assertNotEquals(ATTEMPT, payment.getAttemptId());
        assertEquals(payment.getAttemptId(), payment.getStartedAttemptId(),
                "uzlaştırma beklemeye dönünce kaydı en son başlatılan denemeye döndürür");
    }

    @Test
    void threeDSSuccessIsWrittenToAttemptOutcomes() {
        Payment payment = pendingPayment();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.completeThreeDS(eq(ATTEMPT), any())).thenReturn(result("SUCCEEDED"));

        service.completeThreeDS(callback("success", "1"));

        var outcome = payment.outcome(ATTEMPT).orElseThrow();
        assertEquals("SUCCEEDED", outcome.getStatus());
        assertEquals("iyzico-payment-1", outcome.getIyzicoPaymentId());
        assertEquals(new BigDecimal("25.00"), outcome.getAmount());
        assertNull(outcome.getLastSequence(), "senkron sonucun sırası yok; olayın sırası sonra yazılır");
    }

    @Test
    void threeDSDeclineIsWrittenToAttemptOutcomes() {
        Payment payment = pendingPayment();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(iyzicoService.completeThreeDS(eq(ATTEMPT), any())).thenReturn(result("FAILED"));

        assertEquals("declined", service.completeThreeDS(callback("failure", "0")));

        assertEquals("FAILED", payment.outcome(ATTEMPT).orElseThrow().getStatus());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
    }

    @Test
    void checkoutFormVerifyingIsWrittenToAttemptOutcomes() {
        Payment payment = pendingPayment();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.completeCheckoutForm(ATTEMPT, "form-token")).thenReturn(result("VERIFYING"));

        service.completeCheckoutForm(ATTEMPT.toString(), "form-token");

        assertEquals(PaymentStatus.REVIEW, payment.getStatus());
        assertEquals("VERIFYING", payment.outcome(ATTEMPT).orElseThrow().getStatus());
    }

    @Test
    void statusQuerySuccessIsWrittenToAttemptOutcomes() {
        Payment payment = pendingPayment();
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("SUCCEEDED"));

        service.paymentStatus("buyer", 42L);

        assertEquals("SUCCEEDED", payment.outcome(ATTEMPT).orElseThrow().getStatus());
    }

    @Test
    void expiryThatFindsMoneyTakenWritesAttemptOutcome() {
        Payment payment = pendingPayment();
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("SUCCEEDED"));

        service.expireReservations();

        assertEquals("SUCCEEDED", payment.outcome(ATTEMPT).orElseThrow().getStatus());
    }

    @Test
    void threeDSSuccessOnShippedOrderDoesNotMoveOrderBack() {
        // Eski veri: sipariş kargoda ama ödeme kaydı beklemede. Sipariş durumu geri alınmaz; sonuç tabloya
        // yazılır, olay geldiğinde uzlaştırma parayı admin uyarısıyla bildirir.
        Payment payment = pendingPayment();
        payment.getOrder().setStatus(OrderStatus.SHIPPED);
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(payments.hasShipment(42L)).thenReturn(true);
        when(iyzicoService.completeThreeDS(eq(ATTEMPT), any())).thenReturn(result("SUCCEEDED"));

        service.completeThreeDS(callback("success", "1"));

        assertEquals(OrderStatus.SHIPPED, payment.getOrder().getStatus());
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals("SUCCEEDED", payment.outcome(ATTEMPT).orElseThrow().getStatus());
        verify(cartItems, never()).deleteAll(any());
    }

    @Test
    void expiryNeverExpiresAnOrderThatHasAShipment() {
        // Eski veri: sipariş kargoda ama ödeme kaydı beklemede. Süre dolumu ne kaydı ne siparişi düşürür.
        Payment payment = pendingPayment();
        payment.getOrder().setStatus(OrderStatus.SHIPPED);
        when(payments.findTop100ByStatusAndReservationStartedAtBeforeOrderByReservationStartedAtAsc(eq(PaymentStatus.PENDING), any()))
                .thenReturn(List.of(payment));
        when(payments.hasShipment(42L)).thenReturn(true);
        when(iyzicoService.getAttempt(ATTEMPT)).thenReturn(result("FAILED"));

        assertEquals(0, service.expireReservations());

        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        assertEquals(OrderStatus.SHIPPED, payment.getOrder().getStatus());
        verifyNoInteractions(products);
    }

    @Test
    void threeDSResultStoresIyzicoPaymentIdOnTheRecordLikeTheFormPath() {
        Payment payment = pendingPayment();
        payment.setToken(null);
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.completeThreeDS(eq(ATTEMPT), any())).thenReturn(result("SUCCEEDED"));

        service.completeThreeDS(callback("success", "1"));

        assertEquals("iyzico-payment-1", payment.getToken(), "iade gerekirse doğru iyzico ödemesi bulunmalı");
    }

    private static IyzicoServiceClient.AttemptResult result(String status) {
        return new IyzicoServiceClient.AttemptResult(ATTEMPT, 42L, status, "iyzico-payment-1", null, "t", null, null);
    }

    private static IyzicoServiceClient.ThreeDSCallback callback(String status, String mdStatus) {
        return new IyzicoServiceClient.ThreeDSCallback(status, "iyzico-payment-1", "data",
                ATTEMPT.toString(), mdStatus, "imza");
    }

    private void mockOrderSave() {
        when(orders.saveAndFlush(any(Order.class))).thenAnswer(invocation -> {
            Order order = invocation.getArgument(0);
            order.setId(42L);
            return order;
        });
        when(payments.saveAndFlush(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(payments.save(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    private CartItem mockCart(User user, Product product, int quantity) {
        CartItem item = new CartItem();
        item.setProduct(product);
        item.setQuantity(quantity);
        when(cartItems.findByUser_IdOrderByIdAsc(user.getId())).thenReturn(List.of(item));
        return item;
    }

    private static User buyer() {
        return User.builder().id(7L).username("buyer").build();
    }

    private static Product product(int stock, String price) {
        Product product = new Product();
        product.setId(4L);
        product.setName("Armut");
        product.setPrice(new BigDecimal(price));
        product.setStock(stock);
        product.setActive(true);
        return product;
    }

    private static CheckoutRequest.Card card() {
        return new CheckoutRequest.Card("Test Buyer", "5528790000000008", "12", "2030", "123");
    }

    private static CheckoutRequest request(int quantity, boolean threeDS) {
        return new CheckoutRequest(
                "Test", "Buyer", "05551234567", "buyer@example.com", "12345678901",
                "Istanbul", "Kadikoy", "Moda", "Test adres",
                List.of(new CheckoutRequest.Item(4L, quantity)),
                threeDS, card());
    }

    private static CheckoutRequest formRequest(int quantity) {
        return new CheckoutRequest(
                "Test", "Buyer", "05551234567", "buyer@example.com", "12345678901",
                "Istanbul", "Kadikoy", "Moda", "Test adres",
                List.of(new CheckoutRequest.Item(4L, quantity)),
                false, null);
    }

    /** Kuyruğa yazılmış, sonucu henüz gelmemiş 2D isteği. */
    private static Payment queuedPayment(Instant deadline) {
        Payment payment = pendingPayment();
        payment.setToken(null);
        payment.setLastAttemptStatus("REQUESTED");
        payment.setChargeDeadline(deadline);
        return payment;
    }

    private static Payment pendingPayment() {
        Order order = new Order();
        User user = buyer();
        order.setUser(user);
        order.setId(42L);
        order.setFirstName("Test");
        order.setLastName("Buyer");
        order.setPhone("05551234567");
        order.setCity("Istanbul");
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
        payment.setToken("iyzico-payment-1");
        payment.setAttemptId(ATTEMPT);
        payment.setStatus(PaymentStatus.PENDING);
        return payment;
    }
}
