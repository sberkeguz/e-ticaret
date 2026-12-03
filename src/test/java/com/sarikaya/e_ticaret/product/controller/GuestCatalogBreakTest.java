package com.sarikaya.e_ticaret.product.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.auth.service.JwtService;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.util.Date;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * QA: misafir mağaza açılışını kırma denemeleri. Herkese açık ürün okuma desenine (/api/products/{id})
 * yol hileleriyle başka uç sığdırılabiliyor mu, pasif/test ürün sızıyor mu, geçersiz token misafire
 * düşürülüyor mu.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
class GuestCatalogBreakTest {

    @Autowired private WebApplicationContext context;
    @Autowired private ProductRepository products;
    @Autowired private UserRepository users;
    @Autowired private JwtService jwtService;

    @Value("${jwt.secret}")
    private String jwtSecret;

    private MockMvc mvc;
    private Product visible;
    private Product testOnly;
    private Product inactive;
    private User admin;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        String marker = "qa-misafir" + UUID.randomUUID().toString().substring(0, 8);
        visible = save(marker + " gorunur", false, true);
        testOnly = save(marker + " test", true, true);
        inactive = save(marker + " pasif", false, false);
        admin = users.saveAndFlush(User.builder()
                .username("qa-admin-" + UUID.randomUUID().toString().substring(0, 10))
                .password("test").role(Role.ADMIN).build());
    }

    @AfterEach
    void tearDown() {
        products.deleteById(visible.getId());
        products.deleteById(testOnly.getId());
        products.deleteById(inactive.getId());
        users.deleteById(admin.getId());
    }

    private Product save(String name, boolean testProduct, boolean active) {
        Product product = new Product();
        product.setName(name);
        product.setPrice(new BigDecimal("10.00"));
        product.setStock(5);
        product.setActive(active);
        product.setTestProduct(testProduct);
        return products.saveAndFlush(product);
    }

    private String expiredToken(String username) {
        return Jwts.builder()
                .subject(username)
                .issuedAt(new Date(System.currentTimeMillis() - 3_600_000))
                .expiration(new Date(System.currentTimeMillis() - 60_000))
                .signWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(jwtSecret)), Jwts.SIG.HS256)
                .compact();
    }

    // --- Kontrol: geçerli yönetici token'ı test ürününü görür (yeşil olmalı). ---
    @Test
    void validAdminTokenStillSeesTestProduct() throws Exception {
        mvc.perform(get("/api/products/{id}", testOnly.getId())
                        .header("Authorization", "Bearer " + jwtService.generateToken(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.testProduct").value(true));
    }

    /**
     * HATA: süresi dolmuş yönetici token'ı herkese açık ürün ucunda sessizce misafire düşürülüyor.
     * Değişiklikten önce bu istek kodsuz 403 alıyordu (ön yüz girişe yönlendiriyordu); şimdi 404
     * "Ürün bulunamadı" dönüyor: yönetici 15 dk sonra test ürününü (#16) "yok" görüyor ve ön yüz
     * token'ın düştüğünü hiç fark etmiyor (yenileme denenmiyor).
     */
    @Test
    void expiredAdminTokenIsNotSilentlyDowngradedToGuestOnProductDetail() throws Exception {
        // Kesin: 401 + TOKEN_INVALID (ön yüz bunu görünce token'ı yeniler).
        mvc.perform(get("/api/products/{id}", testOnly.getId())
                        .header("Authorization", "Bearer " + expiredToken(admin.getUsername())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
    }

    /** Aynı hata liste ucunda: süresi dolmuş yönetici token'ıyla liste 200 döner, test ürünü yok. */
    @Test
    void expiredAdminTokenIsNotSilentlyDowngradedToGuestOnList() throws Exception {
        mvc.perform(get("/api/products")
                        .header("Authorization", "Bearer " + expiredToken(admin.getUsername())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
    }

    /** Bozuk imzalı token da misafir gibi işlenmemeli. */
    @Test
    void garbageTokenIsNotSilentlyDowngradedToGuest() throws Exception {
        mvc.perform(get("/api/products/search")
                        .header("Authorization", "Bearer bozuk.token.degeri"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
    }

    @Test
    void guestCannotSeeInactiveProduct() throws Exception {
        mvc.perform(get("/api/products/{id}", inactive.getId())).andExpect(status().isNotFound());
        mvc.perform(get("/api/products/search").param("q", inactive.getName()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    void nonNumericIdDoesNotLeakInternals(CapturedOutput output) throws Exception {
        MvcResult result = mvc.perform(get("/api/products/abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                .andExpect(jsonPath("$.message").value("Geçersiz istek parametresi."))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertFalse(body.contains("Exception") || body.contains("java.") || body.contains("at com."),
                "Hata gövdesi iç ayrıntı sızdırmamalı: " + body);
        assertFalse(body.contains("abc"), "Parametre değeri yanıta yazılmamalı: " + body);
        assertNoErrorLog(output);
    }

    /**
     * Arama parametrelerindeki tür hatası 500 + ERROR log değil, 400 INVALID_PARAMETER olmalı (anonim
     * döngüyle log şişirme / "sunucu hatası oranı" alarmı tetiklenemesin). Değer yanıta ve loga yazılmaz.
     */
    @Test
    void invalidSearchParametersAreBadRequestWithoutErrorLog(CapturedOutput output) throws Exception {
        String bad = "qzx7Degeri";
        for (String param : new String[]{"page", "size", "minPrice", "maxPrice", "categoryIds", "brandIds", "inStock"}) {
            MvcResult result = mvc.perform(get("/api/products/search").param(param, bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.message").value("Geçersiz istek parametresi."))
                    .andReturn();
            assertFalse(result.getResponse().getContentAsString().contains(bad), param + ": değer yanıta yazılmamalı");
        }
        assertFalse(output.getAll().contains(bad), "Parametre değeri loga yazılmamalı");
        assertNoErrorLog(output);
    }

    private static void assertNoErrorLog(CapturedOutput output) {
        assertFalse(output.getAll().contains("Beklenmeyen hata"), "Beklenmeyen hata (ERROR) logu yazılmamalı");
        assertFalse(output.getAll().contains("MethodArgumentTypeMismatchException"), "Yığın izi loga yazılmamalı");
    }

    /**
     * /api/products/{id} desenine yol hileleriyle başka (korumalı) uç sığdırılamamalı. Her deneme ya
     * reddedilmeli (403/400/404/405 ya da güvenlik duvarı istisnası) ya da 200 dönüyorsa test ürünü,
     * sepet/sipariş verisi içermemeli.
     */
    @Test
    void pathTricksDoNotOpenOtherEndpoints() throws Exception {
        String id = String.valueOf(visible.getId());
        String[] paths = {
                "/api/products/" + id + "/",
                "/api/products/" + id + ";jsessionid=x",
                "/api/products/" + id + "/../../cart",
                "/api/products/..%2Fcart",
                "/api/products/%2e%2e/cart",
                "/api/products/" + id + "%2F..%2F..%2Forders",
                "/API/products/" + id,
                "/api/Products/" + id,
                "/api/products/search/",
                "/api/products//" + id,
                "/api/products/" + testOnly.getId(),
                "/api/products/" + id + "/details",
                "/api/products/%5C..%5Ccart",
        };
        for (String path : paths) {
            assertNotOpened(get(java.net.URI.create(path)), path);
        }
        // GET dışı yöntemler herkese açık desenden yararlanamaz.
        for (HttpMethod method : new HttpMethod[]{HttpMethod.HEAD, HttpMethod.TRACE}) {
            MvcResult r = perform(request(method, "/api/products/" + id));
            if (r != null) {
                assertFalse(r.getResponse().getStatus() == 200 && method == HttpMethod.TRACE,
                        method + " 200 dönmemeli");
            }
        }
    }

    private MvcResult perform(MockHttpServletRequestBuilder builder) {
        try {
            return mvc.perform(builder).andReturn();
        } catch (Exception rejectedByFirewall) {
            return null; // StrictHttpFirewall reddi: uç açılmadı.
        }
    }

    private void assertNotOpened(MockHttpServletRequestBuilder builder, String path) throws Exception {
        MvcResult result = perform(builder);
        if (result == null) return;
        int code = result.getResponse().getStatus();
        String body = result.getResponse().getContentAsString();
        if (code == 200) {
            assertFalse(body.contains(testOnly.getName()), path + " test ürünü sızdırdı");
            assertFalse(body.contains("\"quantity\"") || body.contains("\"orderId\"") || body.contains("\"username\""),
                    path + " kullanıcıya özel veri döndü: " + body);
        }
    }
}
