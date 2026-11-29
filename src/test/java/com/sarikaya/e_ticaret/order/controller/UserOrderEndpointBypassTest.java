package com.sarikaya.e_ticaret.order.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * K1 kırma denemeleri: kaldırılan POST /api/orders ucuna başka yollardan ulaşılıp ödeme kaydı
 * olmadan sipariş açılabiliyor mu? Her denemeden sonra sipariş sayısı ve stok değişmemiş olmalı;
 * yanıt 500 değil, anlamlı bir 4xx olmalı.
 */
@IntegrationTest
class UserOrderEndpointBypassTest {
    private static final String PASSWORD = "Orders-test-Password1!";

    @Autowired private WebApplicationContext context;
    @Autowired private OrderRepository orders;
    @Autowired private ProductRepository products;

    private MockMvc mvc;
    private String username;
    private String bearer;
    private Product product;
    private String body;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        username = "bypass_" + UUID.randomUUID().toString().substring(0, 8);
        String credentials = "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}";
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isOk());
        bearer = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader(HttpHeaders.AUTHORIZATION);
        assertNotNull(bearer);

        product = new Product();
        product.setName("Bypass testi");
        product.setPrice(new BigDecimal("10.00"));
        product.setStock(5);
        product.setActive(true);
        product = products.saveAndFlush(product);
        body = """
                {"firstName":"Test","lastName":"Buyer","phone":"05551234567","city":"Istanbul",
                 "district":"Kadikoy","neighborhood":"Moda","address":"Test adres",
                 "items":[{"productId":%d,"quantity":2}]}
                """.formatted(product.getId());
    }

    @AfterEach
    void tearDown() {
        products.deleteById(product.getId());
    }

    @Test
    void methodNotAllowedAnswerIsJson() throws Exception {
        mvc.perform(asUser(post("/api/orders")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        assertNothingCreated();
    }

    /**
     * KIRMIZI (düşük önem). RFC 9110 15.5.6: 405 yanıtı Allow başlığı içermeli. GlobalExceptionHandler
     * HttpRequestMethodNotSupportedException'ı kendi ResponseEntity'siyle döndürdüğü için başlık kayboluyor.
     */
    @Test
    void methodNotAllowedAnswerAdvertisesAllowedMethods() throws Exception {
        mvc.perform(asUser(post("/api/orders")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string(HttpHeaders.ALLOW, org.hamcrest.Matchers.containsString("GET")));
    }

    @Test
    void trailingSlashDoesNotReachAnOrderCreatingHandler() throws Exception {
        MvcResult result = mvc.perform(asUser(post("/api/orders/"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
        int code = result.getResponse().getStatus();
        assertTrue(code == 404 || code == 405, "sonda eğik çizgi: 404/405 beklenir, gelen " + code);
        assertNothingCreated();
    }

    @Test
    void otherContentTypesAreAlsoMethodNotAllowed() throws Exception {
        mvc.perform(asUser(post("/api/orders")).contentType(MediaType.TEXT_PLAIN).content(body))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(asUser(post("/api/orders")).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("firstName", "Test").param("items[0].productId", product.getId().toString())
                        .param("items[0].quantity", "2"))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(asUser(post("/api/orders")))   // gövdesiz, Content-Type yok
                .andExpect(status().isMethodNotAllowed());
        assertNothingCreated();
    }

    @Test
    void putIsNotAnAlternativeWayToCreate() throws Exception {
        mvc.perform(asUser(put("/api/orders")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isMethodNotAllowed());
        assertNothingCreated();
    }

    @Test
    void adminRoleCannotPostAnOrderEither() throws Exception {
        mvc.perform(post("/api/orders").with(user("admin_" + username).roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/admin/orders").with(user("admin_" + username).roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isMethodNotAllowed());
        assertEquals(5, products.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void anonymousPostIsRejectedBeforeReachingMvc() throws Exception {
        MvcResult result = mvc.perform(post("/api/orders").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
        int code = result.getResponse().getStatus();
        assertTrue(code == 401 || code == 403, "girişsiz istek 401/403 almalı, gelen " + code);
        assertNothingCreated();
    }

    @Test
    void crossOriginPostFromAllowedFrontendIsStillMethodNotAllowed() throws Exception {
        mvc.perform(asUser(post("/api/orders")).header(HttpHeaders.ORIGIN, "http://localhost:5173")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isMethodNotAllowed());
        assertNothingCreated();
    }

    private MockHttpServletRequestBuilder asUser(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, bearer);
    }

    private void assertNothingCreated() {
        assertEquals(0, orders.findAllByUserUsernameOrderByCreatedAtDesc(username).size(), "sipariş açılmamalı");
        assertEquals(5, products.findById(product.getId()).orElseThrow().getStock(), "stok değişmemeli");
    }
}
