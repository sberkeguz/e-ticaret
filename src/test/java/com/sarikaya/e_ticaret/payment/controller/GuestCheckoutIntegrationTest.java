package com.sarikaya.e_ticaret.payment.controller;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient.AttemptResult;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.payment.service.PaymentService;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Misafir alışverişi uçtan uca (gerçek veritabanı; iyzico-service sahte): sipariş, gizli takip anahtarı,
 * erişim, kötüye kullanım sınırları, iptal ve başarılı ödeme sonucu.
 */
@IntegrationTest
class GuestCheckoutIntegrationTest {
    private static final String TOKEN = GuestCheckoutController.TOKEN_HEADER;

    @Autowired private WebApplicationContext context;
    @Autowired private ProductRepository products;
    @Autowired private OrderRepository orders;
    @Autowired private PaymentRepository payments;
    @Autowired private PaymentService paymentService;
    @Autowired private ObjectMapper json;
    @MockitoBean private IyzicoServiceClient iyzicoService;

    private MockMvc mvc;
    private Product product;
    private String ip;
    private final List<Long> createdOrders = new ArrayList<>();

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        product = new Product();
        product.setName("Misafir testi " + UUID.randomUUID());
        product.setPrice(new BigDecimal("25.00"));
        product.setStock(5);
        product.setActive(true);
        product = products.saveAndFlush(product);
        ip = randomIp();
        when(iyzicoService.startPayment(anyString(), any(), anyBoolean())).thenAnswer(invocation -> {
            IyzicoServiceClient.StartPayment request = invocation.getArgument(1);
            return new AttemptResult(UUID.randomUUID(), request.orderId(), "AWAITING_3DS", null, null, "t", null,
                    "<div>iyzico form</div>");
        });
    }

    @AfterEach
    void tearDown() {
        for (Long id : createdOrders) {
            payments.findByOrder_Id(id).ifPresent(payments::delete);
            orders.deleteById(id);
        }
        products.deleteById(product.getId());
    }

    @Test
    void guestCanCheckoutWithoutAccountAndOnlyTheTokenOpensTheOrder() throws Exception {
        String email = randomEmail();
        JsonNode body = read(checkout(ip, email, product.getId(), 2).andExpect(status().isOk()));

        assertEquals("form", body.at("/payment/result").asText());
        long orderId = body.get("orderId").asLong();
        String token = body.get("trackingToken").asText();
        createdOrders.add(orderId);
        assertEquals(43, token.length());

        Order order = orders.findById(orderId).orElseThrow();
        assertNull(order.getUser());
        assertEquals(email.toLowerCase(java.util.Locale.ROOT), order.getGuestEmail());
        assertNotEquals(token, order.getGuestTokenHash(), "anahtarın kendisi saklanmamalı");
        assertEquals(3, products.findById(product.getId()).orElseThrow().getStock(), "stok ayrılmalı");

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<IyzicoServiceClient.StartPayment> start = ArgumentCaptor.forClass(IyzicoServiceClient.StartPayment.class);
        verify(iyzicoService).startPayment(key.capture(), start.capture(), eq(false));
        assertTrue(key.getValue().startsWith("g-"));
        assertEquals("guest-" + orderId, start.getValue().buyer().id());

        mvc.perform(get("/api/guest/orders/{id}", orderId).header(TOKEN, token))
                .andExpect(status().isOk());
        mvc.perform(get("/api/guest/orders/{id}/details", orderId).header(TOKEN, token))
                .andExpect(status().isOk());
        mvc.perform(get("/api/guest/orders/{id}", orderId).header(TOKEN, "A".repeat(43)))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/guest/orders/{id}", orderId).header(TOKEN, "kisa"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/guest/orders/{id}", orderId))
                .andExpect(status().isBadRequest());
        when(iyzicoService.getAttempt(any())).thenReturn(
                new AttemptResult(UUID.randomUUID(), orderId, "AWAITING_3DS", null, null, "t", null, null));
        mvc.perform(get("/api/guest/orders/{id}/status", orderId).header(TOKEN, token))
                .andExpect(status().isOk());

        // Admin listesi misafir siparişini de gösterir (left join) ve e-postayla bulunur.
        var page = orders.searchForAdmin("", "%" + email.toLowerCase(java.util.Locale.ROOT) + "%", PageRequest.of(0, 10));
        assertEquals(List.of(orderId), page.getContent().stream().map(Order::getId).toList());
    }

    @Test
    void secondUnpaidGuestOrderFromSameIpOrEmailIsRefused() throws Exception {
        String email = randomEmail();
        createdOrders.add(read(checkout(ip, email, product.getId(), 1).andExpect(status().isOk())).get("orderId").asLong());

        checkout(ip, randomEmail(), product.getId(), 1).andExpect(status().isTooManyRequests());
        checkout(randomIp(), email.toUpperCase(java.util.Locale.ROOT), product.getId(), 1).andExpect(status().isTooManyRequests());
        assertEquals(4, products.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void cancelWithTokenReleasesStockAndUnlocksTheNextOrder() throws Exception {
        JsonNode body = read(checkout(ip, randomEmail(), product.getId(), 2).andExpect(status().isOk()));
        long orderId = body.get("orderId").asLong();
        createdOrders.add(orderId);
        when(iyzicoService.getAttempt(any())).thenReturn(
                new AttemptResult(UUID.randomUUID(), orderId, "AWAITING_3DS", null, null, "t", null, null));

        mvc.perform(post("/api/guest/orders/{id}/cancel", orderId).header(TOKEN, "B".repeat(43)))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/guest/orders/{id}/cancel", orderId).header(TOKEN, body.get("trackingToken").asText()))
                .andExpect(status().isNoContent());

        assertEquals(OrderStatus.CANCELLED, orders.findById(orderId).orElseThrow().getStatus());
        assertEquals(5, products.findById(product.getId()).orElseThrow().getStock());
        createdOrders.add(read(checkout(ip, randomEmail(), product.getId(), 1).andExpect(status().isOk())).get("orderId").asLong());
    }

    @Test
    void successfulGuestPaymentCompletesWithoutTouchingAnyCart() throws Exception {
        JsonNode body = read(checkout(ip, randomEmail(), product.getId(), 1).andExpect(status().isOk()));
        long orderId = body.get("orderId").asLong();
        createdOrders.add(orderId);
        Payment payment = payments.findByOrder_Id(orderId).orElseThrow();
        when(iyzicoService.completeCheckoutForm(eq(payment.getAttemptId()), anyString())).thenReturn(
                new AttemptResult(payment.getAttemptId(), orderId, "SUCCEEDED", "iyz-guest", null, "t", null, null));

        assertEquals("success", paymentService.completeCheckoutForm(payment.getAttemptId().toString(), "tok"));
        assertEquals(PaymentStatus.PAID, payments.findByOrder_Id(orderId).orElseThrow().getStatus());
        assertEquals(OrderStatus.PREPARING, orders.findById(orderId).orElseThrow().getStatus());
    }

    /** Cevap misafire ulaşmadı, aynı anahtarla tekrar denedi: yeni sipariş ve ikinci çekim yok, sipariş geri alınır. */
    @Test
    void retryWithSameKeyReturnsTheSameOrderWithANewTokenAndNeverChargesTwice() throws Exception {
        String email = randomEmail();
        String key = UUID.randomUUID().toString();
        JsonNode first = read(checkout(ip, email, product.getId(), 2, key).andExpect(status().isOk()));
        long orderId = first.get("orderId").asLong();
        createdOrders.add(orderId);
        String lostToken = first.get("trackingToken").asText();

        // Başka ağdan (IP değişti), e-posta büyük harfle: yine aynı sipariş.
        JsonNode retry = read(checkout(randomIp(), email.toUpperCase(java.util.Locale.ROOT), product.getId(), 2, key)
                .andExpect(status().isOk()));
        assertEquals(orderId, retry.get("orderId").asLong());
        assertEquals("processing", retry.at("/payment/result").asText());
        String newToken = retry.get("trackingToken").asText();
        assertNotEquals(lostToken, newToken);

        verify(iyzicoService, org.mockito.Mockito.times(1)).startPayment(anyString(), any(), anyBoolean());
        assertEquals(3, products.findById(product.getId()).orElseThrow().getStock(), "stok bir kez ayrılmalı");
        mvc.perform(get("/api/guest/orders/{id}", orderId).header(TOKEN, newToken)).andExpect(status().isOk());
        mvc.perform(get("/api/guest/orders/{id}", orderId).header(TOKEN, lostToken)).andExpect(status().isNotFound());

        // Aynı anahtar başka e-postayla: sipariş açığa verilmez, yeni sipariş de açılmaz.
        checkout(ip, randomEmail(), product.getId(), 2, key).andExpect(status().isBadRequest());
        assertEquals(3, products.findById(product.getId()).orElseThrow().getStock());
    }

    /** Aynı e-postayla aynı anda iki sipariş: danışma kilidi yüzünden yalnız biri açılır. */
    @Test
    void simultaneousGuestCheckoutsWithSameEmailOpenOnlyOneOrder() throws Exception {
        String email = randomEmail();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            List<java.util.concurrent.Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                String from = randomIp();
                results.add(executor.submit(() -> {
                    start.await();
                    var response = checkout(from, email, product.getId(), 1).andReturn().getResponse();
                    if (response.getStatus() == 200) {
                        synchronized (createdOrders) {
                            createdOrders.add(json.readTree(response.getContentAsString()).get("orderId").asLong());
                        }
                    }
                    return response.getStatus();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (var result : results) statuses.add(result.get(30, java.util.concurrent.TimeUnit.SECONDS));
            statuses.sort(null);
            assertEquals(List.of(200, 429), statuses);
        }
        assertEquals(4, products.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void testProductsCannotBeBoughtAsGuest() throws Exception {
        product.setTestProduct(true);
        products.saveAndFlush(product);
        checkout(ip, randomEmail(), product.getId(), 1).andExpect(status().isNotFound());
        assertEquals(5, products.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void hourlyAttemptLimitCountsFailedAttemptsToo() throws Exception {
        long missingProduct = Long.MAX_VALUE;
        for (int i = 0; i < 10; i++) {
            checkout(ip, randomEmail(), missingProduct, 1).andExpect(status().isNotFound());
        }
        checkout(ip, randomEmail(), product.getId(), 1).andExpect(status().isTooManyRequests());

        String email = randomEmail();
        for (int i = 0; i < 5; i++) {
            checkout(randomIp(), email, missingProduct, 1).andExpect(status().isNotFound());
        }
        checkout(randomIp(), email, product.getId(), 1).andExpect(status().isTooManyRequests());
        assertEquals(5, products.findById(product.getId()).orElseThrow().getStock());
    }

    private ResultActions checkout(String fromIp, String email, long productId, int quantity) throws Exception {
        return checkout(fromIp, email, productId, quantity, UUID.randomUUID().toString());
    }

    private ResultActions checkout(String fromIp, String email, long productId, int quantity, String key) throws Exception {
        String body = """
                {"firstName":"Misafir","lastName":"Alici","phone":"05551234567","email":"%s",
                 "identityNumber":"11111111111","city":"Istanbul","district":"Kadikoy","neighborhood":"Moda",
                 "address":"Test adres","items":[{"productId":%d,"quantity":%d}],"forceThreeDS":false}
                """.formatted(email, productId, quantity);
        return mvc.perform(post("/api/guest/checkout")
                .with(request -> {
                    request.setRemoteAddr(fromIp);
                    return request;
                })
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static String randomEmail() {
        return "Misafir-" + UUID.randomUUID().toString().substring(0, 8) + "@Example.com";
    }

    private static String randomIp() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + r.nextInt(1, 255);
    }
}
