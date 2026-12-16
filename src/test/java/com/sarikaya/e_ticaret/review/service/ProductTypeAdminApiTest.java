package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewApiClient.Response;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ürün türü sırası (admin > kategori > yapay zekâ > belirsiz) ve admin uçları (adım 15, P1). */
@IntegrationTest
@AutoConfigureMockMvc
class ProductTypeAdminApiTest {
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private ProductTypes productTypes;
    private ReviewTestData data;
    private ReviewApiClient api;
    private long admin;
    private long member;
    private final List<Long> categories = new ArrayList<>();

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        admin = data.user("Ada", "Yönetici", "ADMIN");
        member = data.user("Berke", "Güz");
    }

    @AfterEach
    void tearDown() {
        for (Long c : categories) {
            jdbc.update("DELETE FROM product_categories WHERE category_id = ?", c);
            jdbc.update("DELETE FROM category_parents WHERE category_id = ? OR parent_id = ?", c, c);
        }
        data.cleanup();
        for (Long c : categories) {
            jdbc.update("DELETE FROM categories WHERE id = ?", c);
        }
    }

    private long category(String name) {
        Long id = jdbc.queryForObject("INSERT INTO categories (name) VALUES (?) RETURNING id", Long.class,
                name + " " + UUID.randomUUID().toString().substring(0, 6));
        categories.add(id);
        return id;
    }

    private long productIn(long... categoryIds) {
        long p = data.product();
        for (long c : categoryIds) {
            jdbc.update("INSERT INTO product_categories (product_id, category_id) VALUES (?, ?)", p, c);
        }
        return p;
    }

    private void aiGuess(long productId, String type, float confidence) {
        jdbc.update("""
                UPDATE products SET product_type = ?, product_type_source = 'AI', product_type_confidence = ?,
                       product_type_name = name WHERE id = ?""", type, confidence, productId);
    }

    private static String typeBody(String type) {
        return type == null ? "{\"type\":null}" : "{\"type\":\"" + type + "\"}";
    }

    @Test
    void orderIsAdminThenCategoryThenAiThenUnknown() throws Exception {
        long food = category("Meyve");
        long plain = category("Fırsatlar");
        long p = productIn(food, plain);
        assertEquals(ProductTypes.Source.CATEGORY, productTypes.resolve(p).source());
        assertEquals(java.util.Set.of("gida"), productTypes.ofProduct(p));

        // Yapay zekâ tahmini kategori türünü ezmez.
        aiGuess(p, "elektronik", 0.99f);
        assertEquals(java.util.Set.of("gida"), productTypes.ofProduct(p));

        // Kategori tür vermiyorsa yapay zekâ kullanılır.
        long q = productIn(plain);
        assertEquals(ProductTypes.Source.NONE, productTypes.resolve(q).source());
        aiGuess(q, "elektronik", 0.99f);
        ProductTypes.Resolution r = productTypes.resolve(q);
        assertEquals(ProductTypes.Source.AI, r.source());
        assertEquals(java.util.Set.of("elektronik"), r.types());

        // Admin seçimi her şeyi ezer; kaldırılınca otomatiğe döner.
        JsonNode set = api.expect(api.put("/api/admin/products/" + p + "/type", typeBody("kozmetik"), admin), 200);
        assertEquals("ADMIN", set.get("source").asText());
        assertEquals("kozmetik", set.get("adminType").asText());
        assertEquals(java.util.Set.of("kozmetik"), productTypes.ofProduct(p));
        JsonNode cleared = api.expect(api.put("/api/admin/products/" + p + "/type", typeBody(null), admin), 200);
        assertEquals("CATEGORY", cleared.get("source").asText());
        assertTrue(cleared.get("adminType").isNull());
    }

    @Test
    void categoryChoiceBeatsCategoryNameAndCoversChildCategories() throws Exception {
        long parent = category("Mağaza");
        long child = category("Meyve");
        jdbc.update("INSERT INTO category_parents (category_id, parent_id) VALUES (?, ?)", child, parent);
        long p = productIn(child);
        assertEquals(java.util.Set.of("gida"), productTypes.ofProduct(p));

        api.expect(api.put("/api/admin/categories/" + child + "/type", typeBody("kozmetik"), admin), 200);
        assertEquals(java.util.Set.of("kozmetik"), productTypes.ofProduct(p));

        // Üst kategoriye seçilen tür de ürüne geçer.
        api.expect(api.put("/api/admin/categories/" + parent + "/type", typeBody("ev"), admin), 200);
        assertEquals(java.util.Set.of("kozmetik", "ev"), productTypes.ofProduct(p));

        api.expect(api.put("/api/admin/categories/" + child + "/type", typeBody(null), admin), 200);
        assertEquals(java.util.Set.of("gida", "ev"), productTypes.ofProduct(p));
    }

    @Test
    void unknownListShowsOnlyProductsWithoutAnyType() throws Exception {
        long plain = category("Fırsatlar");
        long unknown = productIn(plain);
        long typed = productIn(category("Telefon"));
        long chosen = productIn(plain);
        api.expect(api.put("/api/admin/products/" + chosen + "/type", typeBody("kitap"), admin), 200);
        long guessed = productIn(plain);
        aiGuess(guessed, "giyim", 0.99f);

        JsonNode page = api.expect(api.get("/api/admin/product-types/unknown?size=100", admin), 200);
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(i -> ids.add(i.get("productId").asLong()));
        assertTrue(ids.contains(unknown));
        assertFalse(ids.contains(typed));
        assertFalse(ids.contains(chosen));
        assertFalse(ids.contains(guessed));
    }

    @Test
    void validationAccessAndAudit() throws Exception {
        long p = productIn();
        long c = category("Fırsatlar");
        Response bad = api.put("/api/admin/products/" + p + "/type", typeBody("uzay gemisi"), admin);
        assertEquals(400, bad.status(), bad.raw());
        assertEquals(400, api.put("/api/admin/categories/" + c + "/type", typeBody("Gıda"), admin).status());
        assertEquals(404, api.put("/api/admin/products/999999999/type", typeBody("gida"), admin).status());
        assertEquals(404, api.put("/api/admin/categories/999999999/type", typeBody("gida"), admin).status());
        assertEquals(404, api.get("/api/admin/products/999999999/type", admin).status());
        assertEquals(403, api.put("/api/admin/products/" + p + "/type", typeBody("gida"), member).status());
        assertEquals(403, api.get("/api/admin/product-types", member).status());
        assertTrue(List.of(401, 403).contains(api.get("/api/admin/product-types", null).status()));

        JsonNode options = api.expect(api.get("/api/admin/product-types", admin), 200);
        assertEquals(16, options.size());

        api.expect(api.put("/api/admin/products/" + p + "/type", typeBody("gida"), admin), 200);
        Integer audits = jdbc.queryForObject("""
                SELECT count(*) FROM admin_audit_log WHERE action = 'PRODUCT_TYPE_SET' AND target_id = ?
                  AND actor_user_id = ?""", Integer.class, String.valueOf(p), admin);
        assertEquals(1, audits);

        // Gövdesiz PUT seçimi kaldırır (500 değil); kaldırınca eski "soruldu" izi silinir, yapay zekâ hemen yeniden sorulur.
        jdbc.update("UPDATE products SET product_type_requested_name = name, product_type_requested_at = now() WHERE id = ?", p);
        Response empty = api.put("/api/admin/products/" + p + "/type", "", admin);
        assertEquals(200, empty.status(), empty.raw());
        Integer stale = jdbc.queryForObject("""
                SELECT count(*) FROM products WHERE id = ? AND product_type_source IS NULL
                  AND product_type_requested_name IS NULL AND product_type_requested_at IS NULL""", Integer.class, p);
        assertEquals(1, stale);
        assertEquals(200, api.put("/api/admin/categories/" + c + "/type", "", admin).status());
    }

    @Test
    void everyModelLabelMapsToExactlyOneKnownKey() {
        for (String label : List.of("alet/yedek parça", "ayakkabı", "bebek", "beyaz eşya", "elektronik", "ev", "giyim",
                "gıda", "kitap", "kozmetik", "kırtasiye", "mobilya", "oyuncak/oyun", "sağlık", "temizlik",
                "çanta/aksesuar")) {
            var keys = ProductTypes.of(label);
            assertEquals(1, keys.size(), label + " → " + keys);
            assertTrue(ProductTypes.isKey(keys.iterator().next()), label);
        }
    }
}
