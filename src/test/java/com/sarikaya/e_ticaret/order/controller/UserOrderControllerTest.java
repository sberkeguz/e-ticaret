package com.sarikaya.e_ticaret.order.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sipariş yalnızca ödeme akışıyla (POST /api/payments/checkout) açılır. Kullanıcı tarafındaki
 * /api/orders ucu salt okunurdur: POST ödeme kaydı olmadan sipariş açıp stok düşmemeli.
 */
@IntegrationTest
class UserOrderControllerTest {
    private static final String PASSWORD = "Orders-test-Password1!";

    @Autowired private WebApplicationContext context;
    @Autowired private OrderRepository orders;
    @Autowired private ProductRepository products;

    private MockMvc mvc;
    private String username;
    private String bearer;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        username = "orders_" + UUID.randomUUID().toString().substring(0, 8);
        String credentials = "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}";
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isOk());
        bearer = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader(HttpHeaders.AUTHORIZATION);
        assertNotNull(bearer, "giriş Authorization başlığı vermeli");
    }

    @Test
    void postingAnOrderDirectlyIsNotAllowed() throws Exception {
        Product product = new Product();
        product.setName("Siparis ucu testi");
        product.setPrice(new BigDecimal("10.00"));
        product.setStock(5);
        product.setActive(true);
        product = products.saveAndFlush(product);

        String body = """
                {"firstName":"Test","lastName":"Buyer","phone":"05551234567","city":"Istanbul",
                 "district":"Kadikoy","neighborhood":"Moda","address":"Test adres",
                 "items":[{"productId":%d,"quantity":2}]}
                """.formatted(product.getId());

        mvc.perform(post("/api/orders").header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isMethodNotAllowed());

        assertEquals(0, orders.findAllByUserUsernameOrderByCreatedAtDesc(username).size());
        assertEquals(5, products.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void listingOwnOrdersStillWorks() throws Exception {
        mvc.perform(get("/api/orders").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk());
    }
}
