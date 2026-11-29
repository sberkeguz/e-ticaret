package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Ödeme Formu dönüşü gerçek veritabanıyla (TestContainers): satır kilidi, eşzamanlı dönüşler ve
 * herkese açık /api/payments/form-callback ucunun bilinmeyen denemeyle davranışı.
 */
@IntegrationTest
class CheckoutFormCallbackIntegrationTest {
    @Autowired private PaymentService service;
    @Autowired private UserRepository users;
    @Autowired private OrderRepository orders;
    @Autowired private PaymentRepository payments;
    @Autowired private WebApplicationContext context;
    @MockitoBean private IyzicoServiceClient iyzicoService;

    private User user;
    private Order order;
    private Payment payment;
    private UUID known;

    @BeforeEach
    void setUp() {
        user = users.saveAndFlush(User.builder()
                .username("form-" + UUID.randomUUID()).password("test").role(Role.USER).build());
        order = new Order();
        order.setUser(user);
        order.setFirstName("Test");
        order.setLastName("Buyer");
        order.setPhone("05551234567");
        order.setCity("Istanbul");
        order.setDistrict("Kadikoy");
        order.setNeighborhood("Moda");
        order.setAddress("Test adres");
        order.setTotal(new BigDecimal("10.00"));
        order = orders.saveAndFlush(order);
        known = UUID.randomUUID();
        payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.setAttemptId(known);
        payment = payments.saveAndFlush(payment);
    }

    @AfterEach
    void tearDown() {
        payments.deleteById(payment.getId());
        orders.deleteById(order.getId());
        users.deleteById(user.getId());
    }

    @Test
    void simultaneousReturnsOfTheKnownAttemptAreSerializedAndCallServiceOnce() throws Exception {
        CountDownLatch serviceEntered = new CountDownLatch(1);
        CountDownLatch releaseService = new CountDownLatch(1);
        when(iyzicoService.completeCheckoutForm(eq(known), anyString())).thenAnswer(invocation -> {
            serviceEntered.countDown();
            if (!releaseService.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
            return new IyzicoServiceClient.AttemptResult(known, order.getId(), "SUCCEEDED", "iyz-1", null, "t", null, null);
        });

        try (var executor = Executors.newFixedThreadPool(3)) {
            var first = executor.submit(() -> service.completeCheckoutForm(known.toString(), "tok"));
            assertTrue(serviceEntered.await(10, TimeUnit.SECONDS));
            var second = executor.submit(() -> service.completeCheckoutForm(known.toString(), "tok"));
            // İlk dönüş satırı kilitli tutuyor: ikincisi beklemeli.
            assertThrows(TimeoutException.class, () -> second.get(500, TimeUnit.MILLISECONDS));

            // Bu sırada kaydı olmayan (yerine yenisi gelmiş) bir dönüş kilide takılmadan cevap almalı.
            UUID superseded = UUID.randomUUID();
            when(iyzicoService.forwardSupersededCheckoutForm(eq(superseded), anyString())).thenReturn(
                    new IyzicoServiceClient.AttemptResult(superseded, order.getId(), "SUCCEEDED", "iyz-old", null, "t", null, null));
            var unrelated = executor.submit(() -> service.completeCheckoutForm(superseded.toString(), "old"));
            assertEquals("pending", unrelated.get(5, TimeUnit.SECONDS));

            releaseService.countDown();
            assertEquals("success", first.get(10, TimeUnit.SECONDS));
            assertEquals("success", second.get(10, TimeUnit.SECONDS));
        } finally {
            releaseService.countDown();
        }
        verify(iyzicoService, times(1)).completeCheckoutForm(eq(known), anyString());
        Payment saved = payments.findById(payment.getId()).orElseThrow();
        assertEquals(PaymentStatus.PAID, saved.getStatus());
        assertEquals(OrderStatus.PREPARING, orders.findById(order.getId()).orElseThrow().getStatus());
    }

    @Test
    void simultaneousSupersededReturnsBothShowPendingAndChangeNothing() throws Exception {
        UUID superseded = UUID.randomUUID();
        when(iyzicoService.forwardSupersededCheckoutForm(eq(superseded), anyString())).thenReturn(
                new IyzicoServiceClient.AttemptResult(superseded, order.getId(), "SUCCEEDED", "iyz-old", null, "t", null, null));

        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> service.completeCheckoutForm(superseded.toString(), "old"));
            var b = executor.submit(() -> service.completeCheckoutForm(superseded.toString(), "old"));
            assertEquals("pending", a.get(10, TimeUnit.SECONDS));
            assertEquals("pending", b.get(10, TimeUnit.SECONDS));
        }
        Payment saved = payments.findById(payment.getId()).orElseThrow();
        assertEquals(PaymentStatus.PENDING, saved.getStatus());
        assertEquals(known, saved.getAttemptId());
        assertEquals(OrderStatus.PAYMENT_PENDING, orders.findById(order.getId()).orElseThrow().getStatus());
    }

    /**
     * GÜVENLİK (B3): form-callback herkese açık. Girişsiz biri rastgele bir UUID ve dev (100 KB) bir token
     * gönderirse token biçim sınamasına (en çok 100 karakter, izinli karakterler) takılır: iyzico-service'e
     * hiçbir istek gitmez, veritabanına bakılmaz, sade "error" sonuç sayfası döner.
     * (B3 düzeltmesinden önce bu test, token'ın aynen iletildiğini belgeliyordu.)
     */
    @Test
    void anonymousCallerWithHugeTokenIsAnsweredWithoutCallingIyzicoService() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        UUID random = UUID.randomUUID();
        String bigToken = "x".repeat(100_000);

        mvc.perform(post("/api/payments/form-callback").param("attempt", random.toString())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", bigToken))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("result: \"error\"")));

        verifyNoInteractions(iyzicoService);
    }

    /**
     * Biçimi geçerli kısa token'lı, kaydı olmayan deneme dönüşü (yerine yenisi gelmiş eski form olabilir)
     * hâlâ iyzico-service'e iletilir; ama kısa zaman aşımlı çağrıyla (forwardSupersededCheckoutForm).
     */
    @Test
    void anonymousCallerWithShortValidTokenIsForwardedWithShortTimeoutCall() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        UUID random = UUID.randomUUID();
        String token = "cf-" + UUID.randomUUID();

        mvc.perform(post("/api/payments/form-callback").param("attempt", random.toString())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("result: \"pending\"")));

        verify(iyzicoService, times(1)).forwardSupersededCheckoutForm(random, token);
        verify(iyzicoService, never()).completeCheckoutForm(any(), any());
    }
}
