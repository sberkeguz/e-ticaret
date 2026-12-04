package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.exception.BadRequestException;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * QA (3. tur): Ödeme Formu token'ı (100 karakter sınırı) hiçbir yolda loga yazılmaz: geçersiz biçim,
 * 100/101 karakter sınırı, yerine yenisi gelmiş denemenin iletimi patladığında (hata metninde token olsa da),
 * kayıtlı denemenin senkron sonucu ertelendiğinde.
 */
@ExtendWith(OutputCaptureExtension.class)
class CheckoutFormTokenLogQaTest {
    private static final UUID ATTEMPT = UUID.fromString("0b6c1f7e-7070-4222-8333-944455566677");
    private static final String TOKEN_100 = "Tk9-_." + "q".repeat(94);

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final IyzicoServiceClient iyzicoService = mock(IyzicoServiceClient.class);
    private final PaymentService service = new PaymentService(mock(OrderRepository.class), payments,
            mock(ProductRepository.class), users, mock(CartItemRepository.class), iyzicoService,
            mock(OutboxRelay.class), new TransactionTemplate(mock(PlatformTransactionManager.class)), null);

    @Test
    void tokenIsNeverWrittenToTheLog(CapturedOutput output) {
        assertEquals(100, TOKEN_100.length());
        String token101 = TOKEN_100 + "Z";
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(ATTEMPT.toString(), token101));
        assertThrows(BadRequestException.class, () -> service.completeCheckoutForm(ATTEMPT.toString(), "abc def<script>"));

        // Kaydı olmayan deneme: iletim hata verir, hata metni token'ı içerir.
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.empty());
        when(iyzicoService.forwardSupersededCheckoutForm(eq(ATTEMPT), any()))
                .thenThrow(new IllegalStateException("400 token=" + TOKEN_100));
        assertEquals("pending", service.completeCheckoutForm(ATTEMPT.toString(), TOKEN_100));

        // Kayıtlı deneme: sonuç SUCCEEDED ama uzlaştırma ertelenir (deneme zaten uyarılı/sayılmış değil) —
        // log satırları yine token içermemeli.
        Payment payment = pending();
        when(payments.findByAttemptIdForUpdate(ATTEMPT)).thenReturn(Optional.of(payment));
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(payment.getOrder().getUser()));
        when(iyzicoService.completeCheckoutForm(ATTEMPT, TOKEN_100)).thenReturn(new IyzicoServiceClient.AttemptResult(
                ATTEMPT, 42L, "VERIFYING", "iyz-1", null, "t", null, null));
        assertEquals("review", service.completeCheckoutForm(ATTEMPT.toString(), TOKEN_100));

        assertFalse(output.getAll().contains(TOKEN_100), "token loga yazılmamalı");
        assertFalse(output.getAll().contains("q".repeat(40)), "token parçası da loga yazılmamalı");
    }

    private static Payment pending() {
        User user = User.builder().id(7L).username("buyer").build();
        Order order = new Order();
        order.setId(42L);
        order.setUser(user);
        order.setTotal(new BigDecimal("25.00"));
        order.setStatus(OrderStatus.PAYMENT_PENDING);
        Payment payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.startAttempt(ATTEMPT);
        return payment;
    }
}
