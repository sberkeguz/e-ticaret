package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewApiClient.Response;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.filter.FilterTerms;
import com.sarikaya.e_ticaret.review.filter.FilterTermsCache;
import com.sarikaya.e_ticaret.review.filter.MatchType;
import com.sarikaya.e_ticaret.review.filter.ReviewContentFilter;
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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sahip kararı 2026-12-09: "kesin küfür" işaretli kelime geçen yorum yöneticiye sorulmadan reddedilir (REJECTED,
 * sebep INAPPROPRIATE); işaretsiz kelime eskisi gibi incelemeye düşürür. Silme yok, yazan düzeltip yeniden kaydedebilir.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewSevereProfanityTest {
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private FilterTermsCache termsCache;

    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;
    private final List<String> addedTerms = new ArrayList<>();

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
    }

    @AfterEach
    void tearDown() {
        for (String term : addedTerms) {
            jdbc.update("DELETE FROM review_filter_terms WHERE normalized_term = ?", term);
        }
        jdbc.update("UPDATE review_filter_terms SET severe = true WHERE normalized_term = 'amk'"); // V39 başlangıç değeri
        termsCache.invalidate();
        data.cleanup();
    }

    @Test
    void filterReportsSevereOnlyForMarkedTerms() {
        FilterTerms terms = FilterTerms.of(List.of(new FilterTerms.Term("hafifkelime", MatchType.WORD),
                new FilterTerms.Term("agirkelime", MatchType.PREFIX, true),
                new FilterTerms.Term("piçlik", MatchType.EXACT, true)));
        assertEquals(Set.of(com.sarikaya.e_ticaret.review.filter.FilterReason.PROFANITY),
                ReviewContentFilter.check("Bu ne hafifkelime bir ürün", terms));
        assertEquals(Set.of(com.sarikaya.e_ticaret.review.filter.FilterReason.PROFANITY_SEVERE),
                ReviewContentFilter.check("hafifkelime ve a.g.i.r.k.e.l.i.m.e.l.e.r", terms));
        assertEquals(Set.of(com.sarikaya.e_ticaret.review.filter.FilterReason.PROFANITY_SEVERE),
                ReviewContentFilter.check("Tam bir piçlik yapmışlar", terms));
        assertTrue(ReviewContentFilter.check("Mikrodenetleyici pic ile uyumlu", terms).isEmpty());
    }

    @Test
    void severeWordRejectsWithoutAdminMildWordStillQueues() throws Exception {
        markSevere("amk", true);
        long harsh = buyer("Ali", "Veli");
        long mild = buyer("Ayşe", "Kaya");

        JsonNode rejected = api.expect(create(api.body(1, "Ürün bozuk geldi amk, berbat bir satıcı.", "MASKED"), harsh), 201);
        assertEquals("REJECTED", rejected.get("status").asString());
        assertEquals("INAPPROPRIATE", rejected.get("statusReason").asString());
        assertEquals("PROFANITY_SEVERE", jdbc.queryForObject("SELECT filter_reasons FROM product_reviews WHERE id = ?",
                String.class, rejected.get("id").asLong()));
        assertTrue(jdbc.queryForList("SELECT moderated_by FROM product_reviews WHERE id = ?",
                rejected.get("id").asLong()).getFirst().get("moderated_by") == null);

        JsonNode queued = api.expect(create(api.body(2, "Satıcı tam bir salak, ürün bozuk geldi.", "MASKED"), mild), 201);
        assertEquals("IN_REVIEW", queued.get("status").asString());

        assertEquals(1, pending(), "yalnız hafif kelimeli yorum yöneticiye gider");
        assertEquals(0, api.expect(api.get("/api/products/" + product + "/reviews/summary", null), 200)
                .get("ratingCount").asInt());
    }

    @Test
    void authorCanFixRejectedReviewAndItPublishes() throws Exception {
        markSevere("amk", true);
        long buyer = buyer("Berke", "Güz");
        long id = api.expect(create(api.body(1, "Ürün bozuk geldi amk, berbat bir satıcı.", "MASKED"), buyer), 201)
                .get("id").asLong();

        JsonNode fixed = api.expect(api.put("/api/reviews/" + id,
                api.body(1, "Ürün bozuk geldi, berbat bir satıcı.", "MASKED"), buyer), 200);

        assertEquals("PUBLISHED", fixed.get("status").asString());
        assertTrue(fixed.get("statusReason").isNull());
        assertEquals(1, api.expect(api.get("/api/products/" + product + "/reviews/summary", null), 200)
                .get("ratingCount").asInt());
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT count(*) FROM product_review_revisions WHERE review_id = ? AND status = 'REJECTED'",
                Integer.class, id), "reddedilen sürüm geçmişte kalır");
    }

    @Test
    void publishedReviewEditedIntoSevereWordIsRejectedAndLeavesCounts() throws Exception {
        markSevere("amk", true);
        long buyer = buyer("Can", "Demir");
        long id = api.expect(create(api.body(5, "Güzel ürün, tavsiye ederim.", "MASKED"), buyer), 201)
                .get("id").asLong();
        assertEquals(1, api.expect(api.get("/api/products/" + product + "/reviews/summary", null), 200)
                .get("ratingCount").asInt());

        JsonNode edited = api.expect(api.put("/api/reviews/" + id,
                api.body(1, "Bozuldu amk, sakın almayın.", "MASKED"), buyer), 200);

        assertEquals("REJECTED", edited.get("status").asString());
        assertEquals("INAPPROPRIATE", edited.get("statusReason").asString());
        assertEquals(0, api.expect(api.get("/api/products/" + product + "/reviews/summary", null), 200)
                .get("ratingCount").asInt());
    }

    @Test
    void adminAddsAndTogglesSevereFlagWithAudit() throws Exception {
        long admin = data.user("Ada", "Yönetici", "ADMIN");
        long customer = data.user("Ali", "Veli");
        addedTerms.add("cokkotukelime");

        JsonNode added = api.expect(api.post("/api/admin/review-filter-terms",
                "{\"term\":\"cokkotukelime\",\"matchType\":\"WORD\",\"severe\":true}", admin), 201);
        assertTrue(added.get("severe").asBoolean());
        long termId = added.get("id").asLong();

        JsonNode plain = api.expect(api.post("/api/admin/review-filter-terms",
                "{\"term\":\"azkotukelime\",\"matchType\":\"WORD\"}", admin), 201);
        addedTerms.add("azkotukelime");
        assertFalse(plain.get("severe").asBoolean(), "severe verilmezse false");

        Response forbidden = api.patch("/api/admin/review-filter-terms/" + termId, "{\"severe\":false}", customer);
        assertEquals(403, forbidden.status(), forbidden.raw());

        assertEquals(400, api.patch("/api/admin/review-filter-terms/" + termId, "{}", admin).status(), "boş gövde işareti sessizce kaldırmaz");
        JsonNode off = api.expect(api.patch("/api/admin/review-filter-terms/" + termId, "{\"severe\":false}", admin), 200);
        assertFalse(off.get("severe").asBoolean());
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT count(*) FROM admin_audit_log WHERE action = 'REVIEW_FILTER_TERM_SEVERE' AND target_id = ?",
                Integer.class, String.valueOf(termId)));

        assertEquals(404, api.patch("/api/admin/review-filter-terms/999999", "{\"severe\":true}", admin).status());
        JsonNode list = api.expect(api.get("/api/admin/review-filter-terms", admin), 200);
        boolean seen = false;
        for (JsonNode t : list) {
            if (t.get("id").asLong() == termId) {
                assertFalse(t.get("severe").asBoolean());
                seen = true;
            }
        }
        assertTrue(seen);
    }

    private void markSevere(String normalizedTerm, boolean severe) {
        assertEquals(1, jdbc.update("UPDATE review_filter_terms SET severe = ? WHERE normalized_term = ? AND active",
                severe, normalizedTerm));
        termsCache.invalidate();
    }

    private long pending() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM product_reviews WHERE product_id = ? AND status = 'IN_REVIEW'",
                Long.class, product);
        return n == null ? 0 : n;
    }

    private long buyer(String firstName, String lastName) {
        long id = data.user(firstName, lastName);
        data.deliveredOrder(id, product);
        return id;
    }

    private Response create(String body, Long userId) throws Exception {
        return api.post("/api/products/" + product + "/reviews", body, userId);
    }
}
