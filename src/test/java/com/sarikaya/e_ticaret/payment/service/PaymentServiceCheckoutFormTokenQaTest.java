package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.exception.PaymentServiceUnavailableException;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * QA 2. tur: form-callback token sınırı backend (256) ile iyzico-service (DTO @MaxLength(100),
 * checkout_token VARCHAR(100)) arasında tutarsız. 101-256 karakterlik token gerçek olamaz
 * (iyzico-service onu saklayamaz bile) ama backend kabul edip iletiyor; iyzico-service 400
 * "/problems/bad-request" döner, IyzicoServiceClient bunu PaymentServiceUnavailableException'a çevirir.
 */
class PaymentServiceCheckoutFormTokenQaTest {
    private static final UUID ATTEMPT = UUID.fromString("0b6c1f7e-4444-4222-8333-944455566677");

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final IyzicoServiceClient iyzicoService = mock(IyzicoServiceClient.class);
    private final PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
    private final PaymentService service = new PaymentService(mock(OrderRepository.class), payments,
            mock(ProductRepository.class), mock(UserRepository.class), mock(CartItemRepository.class),
            iyzicoService, mock(OutboxRelay.class), new TransactionTemplate(tm), null);

    /** KIRMIZI: 101 karakter iyzico-service'in sınırını aşar; veritabanına/iyzico-service'e gitmeden reddedilmeli. */
    @Test
    void tokenLongerThanIyzicoServiceLimitIsRejectedBeforeLookupOrForwarding() {
        String token = "a".repeat(101);

        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(ATTEMPT.toString(), token));

        verifyNoInteractions(payments, iyzicoService, tm);
    }

    /**
     * Düzeltme öncesi davranışın belgesiydi (101+ karakterlik token iyzico-service'e gidip 400 dönüyordu).
     * Sınır 100'e inince bu token biçim sınamasında BadRequestException ile reddedilir; test yine geçer
     * (RuntimeException), ama artık iyzico-service'e gidilmez.
     */
    @Test
    void knownAttemptWithOverlongTokenSurfacesAsServiceUnavailableToday() {
        Payment payment = new Payment();
        payment.setStatus(PaymentStatus.PENDING);
        payment.setAttemptId(ATTEMPT);
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(iyzicoService.completeCheckoutForm(any(), any())).thenThrow(new PaymentServiceUnavailableException());

        assertThrows(RuntimeException.class, () -> service.completeCheckoutForm(ATTEMPT.toString(), "a".repeat(150)));
    }

    /** Gerçek iyzico token biçimi (UUID, 36 karakter) ve sahte gateway biçimi ("cf-" + UUID) kabul edilir. */
    @Test
    void realIyzicoTokenFormatIsAccepted() {
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.empty());

        assertEquals("pending", service.completeCheckoutForm(ATTEMPT.toString(), UUID.randomUUID().toString()));
        assertEquals("pending", service.completeCheckoutForm(ATTEMPT.toString(), "cf-" + UUID.randomUUID()));
    }
}
