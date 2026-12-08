package com.sarikaya.e_ticaret.product.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Misafir mağaza: giriş yapmamış ziyaretçi ürün ve kategori okuma uçlarını görür; test ürünleri
 * (yalnız yöneticiye görünür) ona da görünmez. Yazma uçları ve sepet, sipariş, ödeme, profil, yönetim
 * uçları girişsiz isteği eskisi gibi reddeder (girişsiz istek kodsuz 403 alır; bkz. ApiAccessDeniedHandlerTest).
 */
@IntegrationTest
class GuestCatalogAccessTest {

    @Autowired private WebApplicationContext context;
    @Autowired private ProductRepository products;

    private MockMvc mvc;
    private String marker;
    private Product visible;
    private Product testOnly;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        marker = "misafir" + UUID.randomUUID().toString().substring(0, 8);
        visible = save(marker + " gorunur", false);
        testOnly = save(marker + " test", true);
    }

    @AfterEach
    void tearDown() {
        products.deleteById(visible.getId());
        products.deleteById(testOnly.getId());
    }

    private Product save(String name, boolean testProduct) {
        Product product = new Product();
        product.setName(name);
        product.setPrice(new BigDecimal("10.00"));
        product.setStock(5);
        product.setActive(true);
        product.setTestProduct(testProduct);
        return products.saveAndFlush(product);
    }

    @Test
    void guestSeesProductListWithoutTestProducts() throws Exception {
        mvc.perform(get("/api/products"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", hasItem(visible.getId().intValue())))
                .andExpect(jsonPath("$[*].id", not(hasItem(testOnly.getId().intValue()))));
    }

    @Test
    void guestCanSearchWithoutSeeingTestProducts() throws Exception {
        mvc.perform(get("/api/products/search").param("q", marker).param("minPrice", "1").param("maxPrice", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(visible.getId()));
    }

    @Test
    void guestSeesProductDetailButTestProductIsNotFound() throws Exception {
        mvc.perform(get("/api/products/{id}", visible.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value(visible.getName()));
        mvc.perform(get("/api/products/{id}", testOnly.getId()))
                .andExpect(status().isNotFound());
    }

    @Test
    void guestSeesCategoriesAndBrands() throws Exception {
        mvc.perform(get("/api/user/categories")).andExpect(status().isOk());
        mvc.perform(get("/api/user/brands")).andExpect(status().isOk());
    }

    @Test
    void guestCannotWriteProducts() throws Exception {
        String body = "{\"name\":\"x\",\"price\":1,\"stock\":1}";
        assertRejected(post("/api/products").contentType(MediaType.APPLICATION_JSON).content(body));
        assertRejected(put("/api/products/{id}", visible.getId()).contentType(MediaType.APPLICATION_JSON).content(body));
        assertRejected(patch("/api/products/{id}", visible.getId()).contentType(MediaType.APPLICATION_JSON).content(body));
        assertRejected(delete("/api/products/{id}", visible.getId()));
        assertRejected(post("/api/admin/products").contentType(MediaType.APPLICATION_JSON).content(body));
        assertRejected(delete("/api/admin/products/{id}", visible.getId()));
    }

    @Test
    void guestCannotUseCartOrdersPaymentsProfileOrAdmin() throws Exception {
        assertRejected(get("/api/cart"));
        assertRejected(put("/api/cart").contentType(MediaType.APPLICATION_JSON).content("{\"items\":[]}"));
        assertRejected(get("/api/orders"));
        assertRejected(get("/api/orders/1/details"));
        assertRejected(post("/api/payments/checkout").contentType(MediaType.APPLICATION_JSON).content("{}"));
        assertRejected(post("/api/payments/orders/1/pay").contentType(MediaType.APPLICATION_JSON).content("{}"));
        assertRejected(get("/api/profile"));
        assertRejected(get("/api/admin/products"));
        assertRejected(get("/api/admin/orders"));
    }

    /** Yönetici ürün listesi (sayfalı) yalnız ADMIN'e açık; müşteri 403 alır, test ürünü yöneticiye görünür. */
    @Test
    void adminProductListIsAdminOnly() throws Exception {
        mvc.perform(get("/api/admin/products").with(user("musteri").roles("USER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/products").param("q", marker).with(user("yonetici").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.counts.all").value(2))
                .andExpect(jsonPath("$.items[0].name").value(marker + " test"));
    }

    /** Misafir alışverişi: ödeme ekranındaki "ödemeler alınamıyor" bandı misafire de açık (yalnız açık/kapalı). */
    @Test
    void guestCanSeePaymentAvailability() throws Exception {
        assertEquals(200, mvc.perform(get("/api/payments/availability")).andReturn().getResponse().getStatus());
    }

    /** Girişsiz istek mevcut davranışla reddedilir: kodsuz 403 (ön yüz bunu giriş sayfasına yönlendirir). */
    private void assertRejected(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request).andReturn();
        String target = result.getRequest().getMethod() + " " + result.getRequest().getRequestURI();
        assertEquals(403, result.getResponse().getStatus(), target);
        assertFalse(result.getResponse().getContentAsString().contains("ACCESS_DENIED"));
    }
}
