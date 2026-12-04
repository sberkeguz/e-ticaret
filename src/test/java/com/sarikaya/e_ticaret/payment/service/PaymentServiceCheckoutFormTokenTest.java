package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B3: herkese açık form-callback ucuna gelen token, veritabanına ve iyzico-service'e gitmeden önce
 * biçim olarak sınanır (en çok 100 karakter; harf, rakam, '-', '_', '.'). iyzico Ödeme Formu
 * token'ları kısadır; bu sınırı aşan bir dönüş gerçek olamaz.
 * Kaydı bulunmayan denemenin dönüşü kısa zaman aşımlı ayrı çağrıyla iletilir.
 */
class PaymentServiceCheckoutFormTokenTest {
    private static final UUID ATTEMPT = UUID.fromString("0b6c1f7e-3333-4222-8333-944455566677");

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final IyzicoServiceClient iyzicoService = mock(IyzicoServiceClient.class);
    private final PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
    private final PaymentService service = new PaymentService(mock(OrderRepository.class), payments,
            mock(ProductRepository.class), mock(UserRepository.class), mock(CartItemRepository.class),
            iyzicoService, mock(OutboxRelay.class), new TransactionTemplate(tm), null);

    @ParameterizedTest(name = "geçersiz token: {0}")
    @ValueSource(strings = {"tok en", "tok<script>", "tok%00", "tok\"x", "tok/../x", "tok\nx"})
    void tokenWithCharactersOutsideTheAllowedSetIsRejectedBeforeLookupOrForwarding(String token) {
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(ATTEMPT.toString(), token));

        verifyNoInteractions(payments, iyzicoService, tm);
    }

    @Test
    void tokenLongerThan100CharactersIsRejectedBeforeLookupOrForwarding() {
        assertThrows(BadRequestException.class,
                () -> service.completeCheckoutForm(ATTEMPT.toString(), "a".repeat(101)));

        verifyNoInteractions(payments, iyzicoService, tm);
    }

    @Test
    void tokenOf100AllowedCharactersIsAccepted() {
        String token = "aZ09-_.".repeat(15).substring(0, 100);
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.empty());

        assertEquals("pending", service.completeCheckoutForm(ATTEMPT.toString(), token));

        verify(iyzicoService, times(1)).forwardSupersededCheckoutForm(ATTEMPT, token);
    }

    @Test
    void unknownAttemptIsForwardedWithTheShortTimeoutCallNotTheLongOne() {
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.empty());

        assertEquals("pending", service.completeCheckoutForm(ATTEMPT.toString(), "cf-token-1"));

        verify(iyzicoService, times(1)).forwardSupersededCheckoutForm(ATTEMPT, "cf-token-1");
        verify(iyzicoService, never()).completeCheckoutForm(any(), any());
    }
}
