package com.sarikaya.e_ticaret.returns;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.service.OrderAccess;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/**
 * İade talebi uçtan uca (gerçek veritabanı): uygunluk, 14 gün, adet sınırı, erişim, misafir, admin kararları.
 * Not: istekler with(csrf()) KULLANMAZ. Bu uçlar CSRF istemez (yalnız çerezli yenile/çıkış ister); csrf()
 * ise paylaşılan test bağlamındaki CsrfFilter'ın deposunu kalıcı olarak değiştirir ve sonra çalışan
 * AuthCsrfTest gibi testlerde girişin XSRF-TOKEN çerezi kaybolur.
 */
@IntegrationTest
class ReturnRequestIntegrationTest {
    @Autowired private WebApplicationContext context;
    @Autowired private NamedParameterJdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private ObjectMapper json;
    @Autowired private ReturnService service;

    private MockMvc mvc;
    private User customer;
    private User other;
    private User admin;
    private final List<Long> orders = new ArrayList<>();

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        customer = users.saveAndFlush(User.builder().username("iade-" + UUID.randomUUID()).password("x").role(Role.USER).build());
        other = users.saveAndFlush(User.builder().username("iade-diger-" + UUID.randomUUID()).password("x").role(Role.USER).build());
        admin = users.saveAndFlush(User.builder().username("iade-admin-" + UUID.randomUUID()).password("x").role(Role.ADMIN).build());
    }

    @AfterEach
    void tearDown() {
        for (Long id : orders) {
            MapSqlParameterSource p = new MapSqlParameterSource("id", id);
            jdbc.update("DELETE FROM return_request_items WHERE return_request_id IN (SELECT id FROM return_requests WHERE order_id = :id)", p);
            jdbc.update("DELETE FROM return_requests WHERE order_id = :id", p);
            jdbc.update("DELETE FROM order_shipments WHERE order_id = :id", p);
            jdbc.update("DELETE FROM payments WHERE order_id = :id", p);
            jdbc.update("DELETE FROM order_items WHERE order_id = :id", p);
            jdbc.update("DELETE FROM orders WHERE id = :id", p);
        }
        // admin_audit_log yalnız eklenir; admin kullanıcısı (denetim kaydı ona bağlı) silinmez.
        users.deleteAll(List.of(customer, other));
    }

    /** Sipariş: 2 x A (10.00) + 1 x B (25.50). deliveredDaysAgo null ise gönderi yok. */
    private long order(Long userId, String guestTokenHash, String status, String paymentStatus, Integer deliveredDaysAgo) {
        MapSqlParameterSource p = new MapSqlParameterSource("user", userId).addValue("hash", guestTokenHash)
                .addValue("status", status);
        Long id = jdbc.queryForObject("""
                INSERT INTO orders (user_id, guest_token_hash, guest_email, guest_ip, guest_request_key_hash,
                                    status, total, created_at, first_name)
                VALUES (:user, :hash, CASE WHEN CAST(:user AS BIGINT) IS NULL THEN 'misafir@example.com' END,
                        CASE WHEN CAST(:user AS BIGINT) IS NULL THEN '127.0.0.1' END,
                        CASE WHEN CAST(:user AS BIGINT) IS NULL THEN md5(random()::text) || md5(random()::text) END,
                        :status, 45.50, now(), 'Test')
                RETURNING id""", p, Long.class);
        orders.add(id);
        p.addValue("id", id);
        jdbc.update("INSERT INTO order_items (order_id, product_id, product_name, price, quantity) VALUES (:id, NULL, 'Ürün A', 10.00, 2)", p);
        jdbc.update("INSERT INTO order_items (order_id, product_id, product_name, price, quantity) VALUES (:id, NULL, 'Ürün B', 25.50, 1)", p);
        if (paymentStatus != null) {
            jdbc.update("INSERT INTO payments (order_id, status, created_at, reservation_started_at) VALUES (:id, :ps, now(), now())",
                    p.addValue("ps", paymentStatus));
        }
        if (deliveredDaysAgo != null) {
            jdbc.update("""
                    INSERT INTO order_shipments (order_id, request_no, status, status_at)
                    VALUES (:id, 1, 'DELIVERED', now() - make_interval(days => :d))""", p.addValue("d", deliveredDaysAgo));
        }
        return id;
    }

    private long deliveredOrder(int daysAgo) {
        return order(customer.getId(), null, "DELIVERED", "PAID", daysAgo);
    }

    private List<Long> itemIds(long orderId) {
        return jdbc.queryForList("SELECT id FROM order_items WHERE order_id = :id ORDER BY id",
                new MapSqlParameterSource("id", orderId), Long.class);
    }

    private ResultActions perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request);
    }

    private MockHttpServletRequestBuilder create(long orderId, String body) {
        return post("/api/orders/{id}/returns", orderId).with(user(customer))
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String body(String reason, long itemId, int qty) {
        return "{\"reason\":\"" + reason + "\",\"items\":[{\"orderItemId\":" + itemId + ",\"quantity\":" + qty + "}]}";
    }

    private JsonNode read(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString());
    }

    @Test
    void customerRequestsPerItemAndCannotExceedBoughtQuantity() throws Exception {
        long orderId = deliveredOrder(3);
        List<Long> items = itemIds(orderId);

        JsonNode info = read(perform(get("/api/orders/{id}/returns", orderId).with(user(customer))).andExpect(status().isOk()));
        assertTrue(info.get("canRequest").asBoolean());
        assertEquals(2, info.at("/items/0/returnableQuantity").asInt());
        assertNotNull(info.get("deadline").asText());

        JsonNode created = read(perform(create(orderId, body("Beden olmadı, iade etmek istiyorum", items.get(0), 1)))
                .andExpect(status().isCreated()));
        assertEquals("REQUESTED", created.get("status").asText());
        assertEquals(0, created.get("amount").decimalValue().compareTo(new java.math.BigDecimal("10.00")));

        // A'dan 1 kaldı: 2 istenirse 409, 1 istenirse olur.
        perform(create(orderId, body("Bir tane daha iade", items.get(0), 2))).andExpect(status().isConflict());
        perform(create(orderId, body("Bir tane daha iade", items.get(0), 1))).andExpect(status().isCreated());
        perform(create(orderId, body("Bir tane daha iade", items.get(0), 1))).andExpect(status().isConflict());

        // Başka siparişin satırı, sıfır adet, aynı satır iki kez, kısa sebep: 400
        long otherOrder = deliveredOrder(1);
        perform(create(orderId, body("Geçersiz ürün", itemIds(otherOrder).get(0), 1))).andExpect(status().isBadRequest());
        perform(create(orderId, body("Sıfır adet", items.get(1), 0))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ITEMS"));
        perform(create(orderId, "{\"reason\":\"Aynı satır\",\"items\":[{\"orderItemId\":" + items.get(1)
                + ",\"quantity\":1},{\"orderItemId\":" + items.get(1) + ",\"quantity\":1}]}")).andExpect(status().isBadRequest());
        perform(create(orderId, body("kısa", items.get(1), 1))).andExpect(status().isBadRequest());
        perform(create(orderId, "{\"reason\":\"Ürün yok\",\"items\":[]}")).andExpect(status().isBadRequest());

        // Reddedilen talep adedi geri açar.
        JsonNode b = read(perform(create(orderId, body("B ürünü kırık geldi", items.get(1), 1))).andExpect(status().isCreated()));
        perform(post("/api/admin/returns/{id}", b.get("id").asLong()).with(user(admin))
                .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"REJECT\",\"note\":\"Fotoğraf gerekli\"}"))
                .andExpect(status().isOk());
        info = read(perform(get("/api/orders/{id}/returns", orderId).with(user(customer))));
        assertEquals(1, info.at("/items/1/returnableQuantity").asInt());
        assertEquals("Fotoğraf gerekli", info.at("/requests/2/adminNote").asText());
    }

    @Test
    void onlyDeliveredPaidOrdersWithinFourteenDays() throws Exception {
        long late = deliveredOrder(15);
        long ok = deliveredOrder(13);
        long shipped = order(customer.getId(), null, "SHIPPED", "PAID", null);
        long unpaid = order(customer.getId(), null, "DELIVERED", "FAILED", 1);
        long noShipment = order(customer.getId(), null, "DELIVERED", "PAID", null);

        for (long id : List.of(late, shipped, unpaid, noShipment)) {
            JsonNode info = read(perform(get("/api/orders/{id}/returns", id).with(user(customer))).andExpect(status().isOk()));
            assertFalse(info.get("canRequest").asBoolean(), "sipariş " + id);
            assertFalse(info.get("blockedReason").isNull());
            perform(create(id, body("İade etmek istiyorum", itemIds(id).get(0), 1))).andExpect(status().isConflict());
        }
        perform(create(ok, body("İade etmek istiyorum", itemIds(ok).get(0), 1))).andExpect(status().isCreated());
    }

    @Test
    void othersAndAnonymousCannotSeeOrRequest() throws Exception {
        long orderId = deliveredOrder(1);
        perform(get("/api/orders/{id}/returns", orderId).with(user(other))).andExpect(status().isNotFound());
        perform(post("/api/orders/{id}/returns", orderId).with(user(other))
                .contentType(MediaType.APPLICATION_JSON).content(body("Benim değil ama", itemIds(orderId).get(0), 1)))
                .andExpect(status().isNotFound());
        int status = perform(get("/api/orders/{id}/returns", orderId)).andReturn().getResponse().getStatus();
        assertTrue(status == 401 || status == 403, "girişsiz: " + status);
        // Hesaplı sipariş misafir ucundan açılmaz.
        perform(get("/api/guest/orders/{id}/returns", orderId).header("X-Order-Token", "A".repeat(43)))
                .andExpect(status().isNotFound());
        // Müşteri admin ucunu kullanamaz.
        perform(get("/api/admin/returns").with(user(customer))).andExpect(status().isForbidden());
    }

    @Test
    void guestWithTrackingTokenCanRequest() throws Exception {
        String token = OrderAccess.GuestToken.generate();
        long orderId = order(null, OrderAccess.GuestToken.hash(token), "DELIVERED", "PAID", 2);
        long item = itemIds(orderId).get(1);

        perform(get("/api/guest/orders/{id}/returns", orderId).header("X-Order-Token", OrderAccess.GuestToken.generate()))
                .andExpect(status().isNotFound());
        JsonNode info = read(perform(get("/api/guest/orders/{id}/returns", orderId).header("X-Order-Token", token))
                .andExpect(status().isOk()));
        assertTrue(info.get("canRequest").asBoolean());
        perform(post("/api/guest/orders/{id}/returns", orderId).header("X-Order-Token", token)
                .contentType(MediaType.APPLICATION_JSON).content(body("Misafir iadesi", item, 1)))
                .andExpect(status().isCreated());
    }

    @Test
    void adminFlowApproveThenRefundedWithAudit() throws Exception {
        long orderId = deliveredOrder(1);
        long id = read(perform(create(orderId, body("Kusurlu ürün geldi", itemIds(orderId).get(1), 1)))).get("id").asLong();

        JsonNode count = read(perform(get("/api/admin/returns/pending-count").with(user(admin))).andExpect(status().isOk()));
        assertTrue(count.get("count").asLong() >= 1);
        JsonNode page = read(perform(get("/api/admin/returns?status=ALL&size=50").with(user(admin))).andExpect(status().isOk()));
        assertTrue(page.get("total").asLong() >= 1);

        // Onaylanmamış talep "para iade edildi" olamaz; ret notsuz olmaz; geçersiz işlem 400.
        decide(id, "{\"action\":\"REFUNDED\"}").andExpect(status().isConflict());
        decide(id, "{\"action\":\"REJECT\"}").andExpect(status().isBadRequest());
        decide(id, "{\"action\":\"SIL\"}").andExpect(status().isBadRequest());

        decide(id, "{\"action\":\"APPROVE\"}").andExpect(status().isOk());
        decide(id, "{\"action\":\"APPROVE\"}").andExpect(status().isConflict());
        decide(id, "{\"action\":\"REJECT\",\"note\":\"geç\"}").andExpect(status().isConflict());
        JsonNode done = read(decide(id, "{\"action\":\"REFUNDED\",\"note\":\"iyzico'dan iade edildi\"}").andExpect(status().isOk()));
        assertEquals("REFUNDED", done.get("status").asText());
        assertFalse(done.get("refundedAt").isNull());

        List<Map<String, Object>> audit = jdbc.queryForList("""
                SELECT action, details::text AS details FROM admin_audit_log
                 WHERE actor_user_id = :a AND target_type = 'RETURN_REQUEST' AND target_id = :t ORDER BY id""",
                new MapSqlParameterSource("a", admin.getId()).addValue("t", String.valueOf(id)));
        assertEquals(List.of("RETURN_APPROVE", "RETURN_REFUNDED"), audit.stream().map(r -> r.get("action")).toList());
        assertFalse(String.valueOf(audit.getFirst().get("details")).contains("Kusurlu"), "sebep denetim kaydına girmez");

        decide(999_999_999L, "{\"action\":\"APPROVE\"}").andExpect(status().isNotFound());
    }

    private ResultActions decide(long id, String body) throws Exception {
        return perform(post("/api/admin/returns/{id}", id).with(user(admin))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void concurrentRequestsCannotReserveMoreThanBought() throws Exception {
        long orderId = deliveredOrder(1);
        long item = itemIds(orderId).get(0); // 2 adet
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit((Callable<Boolean>) () -> {
                start.await();
                try {
                    service.create(OrderAccess.user(customer.getUsername()), orderId, "Eşzamanlı iade",
                            List.of(new ReturnService.NewItem(item, 1)));
                    return true;
                } catch (ReturnException e) {
                    return false;
                }
            }));
        }
        start.countDown();
        int ok = 0;
        for (Future<Boolean> f : results) {
            ok += f.get() ? 1 : 0;
        }
        pool.shutdown();
        assertEquals(2, ok);
        Integer reserved = jdbc.queryForObject("SELECT sum(quantity) FROM return_request_items WHERE order_item_id = :i",
                new MapSqlParameterSource("i", item), Integer.class);
        assertEquals(2, reserved);
    }
}
