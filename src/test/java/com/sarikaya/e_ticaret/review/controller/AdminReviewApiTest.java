package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.audit.entity.AdminAuditEntry;
import com.sarikaya.e_ticaret.audit.repository.AdminAuditRepository;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewApiClient.Response;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.filter.FilterTermsCache;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P8: admin moderasyon API'si ve filtre kelime yönetimi. */
@IntegrationTest
@AutoConfigureMockMvc
class AdminReviewApiTest {
    private static final String TEXT = "Kumaşı kaliteli, beden tam oldu.";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private AdminAuditRepository audit;
    @Autowired private FilterTermsCache termsCache;
    @Autowired private ReviewStatsService stats;
    @Autowired private PlatformTransactionManager transactionManager;

    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;
    private long admin;
    private final List<String> addedTerms = new ArrayList<>();

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
        admin = data.user("Ada", "Yönetici", "ADMIN");
    }

    @AfterEach
    void tearDown() {
        for (String term : addedTerms) {
            jdbc.update("DELETE FROM review_filter_terms WHERE normalized_term = ?", term);
        }
        termsCache.invalidate();
        data.cleanup();
    }

    @Test
    void customersGetCodedForbiddenOnEveryAdminEndpoint() throws Exception {
        long customer = data.user("Ali", "Veli");
        long review = data.review(product, customer, 5, TEXT, "PUBLISHED");
        List<Response> responses = List.of(
                api.get("/api/admin/reviews", customer),
                api.get("/api/admin/reviews/pending-count", customer),
                api.post(actionUrl(review, "hide"), "{\"note\":\"Uygunsuz içerik.\"}", customer),
                api.post(actionUrl(review, "restore"), "", customer),
                api.post(actionUrl(review, "publish"), data.publishBody(review), customer),
                api.post(actionUrl(review, "reject"), data.rejectBody(review, "LINK"), customer),
                api.get("/api/admin/review-filter-terms", customer),
                api.post("/api/admin/review-filter-terms", "{\"term\":\"deneme\",\"matchType\":\"WORD\"}", customer),
                api.delete("/api/admin/review-filter-terms/1", customer));
        for (Response response : responses) {
            assertEquals(403, response.status(), response.raw());
            assertEquals("ACCESS_DENIED", response.code());
        }
        assertEquals("PUBLISHED", status(review));
    }

    @Test
    void listShowsRealUserFilterReasonsAndCurrentPurchaseFlag() throws Exception {
        long author = data.user("Zeynep", "Yıldız");
        data.contactDetails(author, "zeynep@ornek-posta.com", "05321112233");
        long order = data.deliveredOrder(author, product);
        long review = data.review(product, author, 2, "Bana 0532 111 22 33 numarasından ulaşın.", "IN_REVIEW");
        jdbc.update("UPDATE product_reviews SET filter_reasons = 'CONTACT,LINK' WHERE id = ?", review);

        JsonNode page = api.expect(api.get("/api/admin/reviews?productId=" + product, admin), 200);

        assertEquals(1, page.get("totalItems").asLong());
        JsonNode item = page.get("items").get(0);
        assertEquals(review, item.get("id").asLong());
        assertEquals(product, item.get("productId").asLong());
        assertTrue(item.get("productName").asString().startsWith("Yorum ürünü"));
        assertEquals("IN_REVIEW", item.get("status").asString());
        assertEquals(List.of("CONTACT", "LINK"), strings(item.get("filterReasons")));
        assertEquals(author, item.get("user").get("id").asLong());
        assertEquals(data.username(author), item.get("user").get("username").asString());
        assertEquals("Zeynep", item.get("user").get("firstName").asString());
        assertEquals("Yıldız", item.get("user").get("lastName").asString());
        assertEquals("zeynep@ornek-posta.com", item.get("user").get("email").asString());
        assertEquals("B**** G**", item.get("displayName").asString());
        assertTrue(item.get("purchaseValid").asBoolean());

        jdbc.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", order);
        JsonNode after = api.expect(api.get("/api/admin/reviews?productId=" + product, admin), 200);
        assertFalse(after.get("items").get(0).get("purchaseValid").asBoolean());
    }

    @Test
    void listFiltersAndPages() throws Exception {
        long a = data.review(product, data.user("A", "A"), 5, TEXT, "PUBLISHED");
        long b = data.review(product, data.user("B", "B"), 1, TEXT, "IN_REVIEW");
        long c = data.review(product, data.user("C", "C"), 5, null, "HIDDEN");
        long d = data.review(product, data.user("D", "D"), 3, TEXT, "DELETED");
        jdbc.update("UPDATE product_reviews SET created_at = '2026-10-01T09:00:00Z' WHERE id = ?", a);
        jdbc.update("UPDATE product_reviews SET created_at = '2026-10-15T09:00:00Z' WHERE id = ?", b);
        jdbc.update("UPDATE product_reviews SET created_at = '2026-10-20T09:00:00Z' WHERE id = ?", c);
        String base = "/api/admin/reviews?productId=" + product;

        assertEquals(List.of(c, b, a), ids(api.expect(api.get(base, admin), 200)));
        assertEquals(List.of(d), ids(api.expect(api.get(base + "&status=DELETED", admin), 200)));
        assertEquals(List.of(b), ids(api.expect(api.get(base + "&status=IN_REVIEW", admin), 200)));
        assertEquals(List.of(c, a), ids(api.expect(api.get(base + "&rating=5", admin), 200)));
        assertEquals(List.of(b), ids(api.expect(api.get(base + "&from=2026-10-10&to=2026-10-15", admin), 200)));
        assertEquals(List.of(c, b), ids(api.expect(api.get(base + "&from=2026-10-15", admin), 200)));

        JsonNode first = api.expect(api.get(base + "&size=2&page=0", admin), 200);
        assertEquals(List.of(c, b), ids(first));
        assertEquals(3, first.get("totalItems").asLong());
        assertEquals(2, first.get("totalPages").asInt());
        assertEquals(List.of(a), ids(api.expect(api.get(base + "&size=2&page=1", admin), 200)));

        for (String bad : List.of("status=YOK", "rating=7", "from=2026-13-01", "to=dun", "page=-1", "productId=abc",
                "rating=x")) {
            Response response = api.get("/api/admin/reviews?" + bad, admin);
            assertEquals(400, response.status(), bad + " → " + response.raw());
            assertFalse(response.code().isBlank());
        }
    }

    @Test
    void hideAndRestoreUpdateCountsImmediatelyAndWriteAudit() throws Exception {
        long author = data.user("Berke", "Güz");
        long review = data.review(product, author, 5, TEXT, "PUBLISHED");
        data.review(product, data.user("Ali", "Veli"), 1, TEXT, "PUBLISHED");
        recompute();
        assertEquals(2, ratingCount());

        JsonNode hidden = api.expect(api.post(actionUrl(review, "hide"), "{\"note\":\"  Ürünle ilgisiz.  \"}", admin), 200);

        assertEquals("HIDDEN", hidden.get("status").asString());
        assertEquals("Ürünle ilgisiz.", hidden.get("hideNote").asString());
        assertEquals(1, ratingCount());
        assertEquals("1.0", api.expect(api.get(summaryUrl(), null), 200).get("averageRating").asString());
        assertEquals(admin, jdbc.queryForObject("SELECT moderated_by FROM product_reviews WHERE id = ?", Long.class, review));
        assertEquals(409, api.post(actionUrl(review, "hide"), "{\"note\":\"Tekrar.\"}", admin).status());
        assertEquals("INVALID_TRANSITION", api.post(actionUrl(review, "publish"), data.publishBody(review), admin).code());

        JsonNode restored = api.expect(api.post(actionUrl(review, "restore"), "", admin), 200);

        assertEquals("PUBLISHED", restored.get("status").asString());
        assertEquals(2, ratingCount());
        assertEquals(409, api.post(actionUrl(review, "restore"), "", admin).status());

        List<AdminAuditEntry> entries = audit.findAllByTargetTypeAndTargetIdOrderByIdAsc("PRODUCT_REVIEW", String.valueOf(review));
        assertEquals(List.of("REVIEW_HIDE", "REVIEW_RESTORE"), entries.stream().map(AdminAuditEntry::getAction).toList());
        assertTrue(entries.stream().allMatch(e -> e.getActorUserId() == admin));
        assertEquals("PUBLISHED", entries.getFirst().getDetails().get("from"));
        assertEquals("HIDDEN", entries.getFirst().getDetails().get("to"));
        assertFalse(entries.getFirst().getDetails().containsKey("note"));
    }

    @Test
    void hideNoteIsRequiredAndChecked() throws Exception {
        long review = data.review(product, data.user("Berke", "Güz"), 5, TEXT, "PUBLISHED");
        for (String body : List.of("{}", "{\"note\":null}", "{\"note\":\"   \"}", "{\"note\":\"Kötü\\u0000not\"}",
                "{\"note\":\"" + "a".repeat(501) + "\"}", "")) {
            Response response = api.post(actionUrl(review, "hide"), body, admin);
            assertEquals(400, response.status(), body + " → " + response.raw());
            assertFalse(response.code().isBlank());
        }
        assertEquals("PUBLISHED", status(review));
        api.expect(api.post(actionUrl(review, "hide"), "{\"note\":\"" + "a".repeat(500) + "\"}", admin), 200);
    }

    @Test
    void publishAndRejectDecideOnReviewsWaitingInReview() throws Exception {
        long author = data.user("Berke", "Güz");
        data.deliveredOrder(author, product);
        long waiting = data.review(product, author, 4, TEXT, "IN_REVIEW");

        JsonNode published = api.expect(api.post(actionUrl(waiting, "publish"), data.publishBody(waiting), admin), 200);
        assertEquals("PUBLISHED", published.get("status").asString());
        assertEquals(1, ratingCount());
        assertEquals(409, api.post(actionUrl(waiting, "publish"), data.publishBody(waiting), admin).status());
        assertEquals(409, api.post(actionUrl(waiting, "reject"), data.rejectBody(waiting, "LINK"), admin).status());

        long other = data.user("Ali", "Veli");
        data.deliveredOrder(other, product);
        long second = data.review(product, other, 1, TEXT, "IN_REVIEW");
        for (String body : List.of("{}", "{\"reason\":null}", "{\"reason\":\"YOK\"}", "")) {
            Response response = api.post(actionUrl(second, "reject"), body, admin);
            assertEquals(400, response.status(), body + " → " + response.raw());
            assertFalse(response.code().isBlank());
        }
        JsonNode rejected = api.expect(api.post(actionUrl(second, "reject"), data.rejectBody(second, "FORMAT"), admin), 200);
        assertEquals("REJECTED", rejected.get("status").asString());
        assertEquals("FORMAT", rejected.get("rejectReason").asString());
        JsonNode me = api.expect(api.get("/api/products/" + product + "/reviews/me", other), 200);
        assertEquals("FORMAT", me.get("review").get("statusReason").asString());
        assertEquals(409, api.post(actionUrl(second, "hide"), "{\"note\":\"Not.\"}", admin).status());
        assertEquals(1, ratingCount());

        assertEquals(List.of("REVIEW_PUBLISH"), actions(waiting));
        assertEquals(List.of("REVIEW_REJECT"), actions(second));
        assertEquals("FORMAT", audit.findAllByTargetTypeAndTargetIdOrderByIdAsc("PRODUCT_REVIEW", String.valueOf(second))
                .getFirst().getDetails().get("reason"));
    }

    @Test
    void rejectAcceptsSeveralReasonsShowsAllToAuthorAndAudits() throws Exception {
        // Sahip isteği 2026-12-09: ret ekranında birden fazla sebep seçilebilir.
        long author = data.user("Ali", "Veli");
        data.deliveredOrder(author, product);
        long review = data.review(product, author, 1, TEXT, "IN_REVIEW");
        String seen = data.seen(review).toString();
        for (String body : List.of("{\"reasons\":[],\"expectedUpdatedAt\":\"" + seen + "\"}",
                "{\"reasons\":[null],\"expectedUpdatedAt\":\"" + seen + "\"}",
                "{\"reasons\":[\"YOK\"],\"expectedUpdatedAt\":\"" + seen + "\"}")) {
            Response response = api.post(actionUrl(review, "reject"), body, admin);
            assertEquals(400, response.status(), body + " → " + response.raw());
        }

        JsonNode rejected = api.expect(api.post(actionUrl(review, "reject"),
                "{\"reasons\":[\"INAPPROPRIATE\",\"LINK\",\"LINK\"],\"expectedUpdatedAt\":\"" + seen + "\"}", admin), 200);
        assertEquals("REJECTED", rejected.get("status").asString());
        assertEquals("LINK", rejected.get("rejectReason").asString(), "ilk sebep sabit sıradan");
        assertEquals(List.of("LINK", "INAPPROPRIATE"), strings(rejected.get("rejectReasons")));
        assertEquals("LINK,INAPPROPRIATE", jdbc.queryForObject(
                "SELECT reject_reasons FROM product_reviews WHERE id = ?", String.class, review));

        JsonNode own = api.expect(api.get("/api/products/" + product + "/reviews/me", author), 200).get("review");
        assertEquals("LINK", own.get("statusReason").asString());
        assertEquals(List.of("LINK", "INAPPROPRIATE"), strings(own.get("statusReasons")));
        assertEquals("LINK,INAPPROPRIATE", audit.findAllByTargetTypeAndTargetIdOrderByIdAsc("PRODUCT_REVIEW",
                String.valueOf(review)).getFirst().getDetails().get("reasons"));

        JsonNode list = api.expect(api.get("/api/admin/reviews?productId=" + product + "&status=REJECTED", admin), 200);
        assertEquals(List.of("LINK", "INAPPROPRIATE"), strings(list.get("items").get(0).get("rejectReasons")));

        // Yazan düzeltince sebepler temizlenir.
        JsonNode fixed = api.expect(api.put("/api/reviews/" + review, api.body(1, TEXT, "MASKED"), author), 200);
        assertEquals("PUBLISHED", fixed.get("status").asString());
        assertTrue(strings(fixed.get("statusReasons")).isEmpty());
        assertTrue(jdbc.queryForList("SELECT reject_reasons, reject_reason FROM product_reviews WHERE id = ?", review)
                .getFirst().values().stream().allMatch(java.util.Objects::isNull));
    }

    @Test
    void adminCanPublishRejectedReviewReasonsClearedCountedAudited() throws Exception {
        // Sahip isteği 2026-12-09: yönetici reddedilen her yorumu (kendi reddi ya da otomatik ret) yayına alabilir.
        long author = data.user("Ali", "Veli");
        data.deliveredOrder(author, product);
        long review = data.review(product, author, 2, TEXT, "IN_REVIEW");
        api.expect(api.post(actionUrl(review, "reject"), data.rejectBody(review, "LINK"), admin), 200);
        assertEquals(0, ratingCount());

        String stale = data.publishBody(review);
        jdbc.update("UPDATE product_reviews SET updated_at = updated_at + interval '1 second' WHERE id = ?", review);
        assertEquals(409, api.post(actionUrl(review, "publish"), stale, admin).status(), "görülmeyen sürüm yayımlanmaz");
        assertEquals(403, api.post(actionUrl(review, "publish"), data.publishBody(review), data.user("Musteri", "Bir")).status());

        JsonNode published = api.expect(api.post(actionUrl(review, "publish"), data.publishBody(review), admin), 200);
        assertEquals("PUBLISHED", published.get("status").asString());
        assertTrue(published.get("rejectReason").isNull());
        assertTrue(strings(published.get("rejectReasons")).isEmpty());
        assertEquals(1, ratingCount());
        JsonNode own = api.expect(api.get("/api/products/" + product + "/reviews/me", author), 200).get("review");
        assertEquals("PUBLISHED", own.get("status").asString());
        assertTrue(own.get("statusReason").isNull());
        var details = audit.findAllByTargetTypeAndTargetIdOrderByIdAsc("PRODUCT_REVIEW", String.valueOf(review)).getLast().getDetails();
        assertEquals("REVIEW_PUBLISH", audit.findAllByTargetTypeAndTargetIdOrderByIdAsc("PRODUCT_REVIEW", String.valueOf(review)).getLast().getAction());
        assertEquals("REJECTED", details.get("from"));

        // Otomatik ret (moderated_by boş) de yayına alınabilir; artık yönetici kararı olarak işaretlenir.
        long other = data.user("Oto", "Ret");
        data.deliveredOrder(other, product);
        long auto = data.review(product, other, 1, TEXT, "REJECTED");
        jdbc.update("UPDATE product_reviews SET reject_reason = 'INAPPROPRIATE', reject_reasons = 'INAPPROPRIATE',"
                + " filter_reasons = 'PROFANITY_SEVERE' WHERE id = ?", auto);
        api.expect(api.post(actionUrl(auto, "publish"), data.publishBody(auto), admin), 200);
        assertEquals(2, ratingCount());
        assertEquals(admin, jdbc.queryForObject("SELECT moderated_by FROM product_reviews WHERE id = ?", Long.class, auto));
        assertEquals(409, api.post(actionUrl(auto, "reject"), data.rejectBody(auto, "LINK"), admin).status(),
                "yayındaki yorum reddedilmez (gizlenir)");
    }

    @Test
    void oldSingleReasonRowsStillShowTheirReason() throws Exception {
        long author = data.user("Eski", "Kayit");
        long review = data.review(product, author, 2, TEXT, "REJECTED");
        jdbc.update("UPDATE product_reviews SET reject_reason = 'CONTACT', reject_reasons = NULL WHERE id = ?", review);
        JsonNode list = api.expect(api.get("/api/admin/reviews?productId=" + product + "&status=REJECTED", admin), 200);
        assertEquals(List.of("CONTACT"), strings(list.get("items").get(0).get("rejectReasons")));
    }

    @Test
    void deletedAndMissingReviewsCannotBeModerated() throws Exception {
        long deleted = data.review(product, data.user("Berke", "Güz"), 5, TEXT, "DELETED");
        assertEquals(409, api.post(actionUrl(deleted, "hide"), "{\"note\":\"Not.\"}", admin).status());
        assertEquals(409, api.post(actionUrl(deleted, "restore"), "", admin).status());
        Response missing = api.post(actionUrl(Long.MAX_VALUE, "publish"), data.publishBody(Long.MAX_VALUE), admin);
        assertEquals(404, missing.status(), missing.raw());
        assertEquals("REVIEW_NOT_FOUND", missing.code());
        assertEquals(List.of(), actions(deleted));
    }

    @Test
    void pendingCountCountsReviewsWaitingInReview() throws Exception {
        long before = api.expect(api.get("/api/admin/reviews/pending-count", admin), 200).get("count").asLong();
        long first = data.review(product, data.user("A", "A"), 5, TEXT, "IN_REVIEW");
        data.review(product, data.user("B", "B"), 5, TEXT, "IN_REVIEW");
        data.review(product, data.user("C", "C"), 5, TEXT, "HIDDEN");
        assertEquals(before + 2, api.expect(api.get("/api/admin/reviews/pending-count", admin), 200).get("count").asLong());
        api.expect(api.post(actionUrl(first, "publish"), data.publishBody(first), admin), 200);
        assertEquals(before + 1, api.expect(api.get("/api/admin/reviews/pending-count", admin), 200).get("count").asLong());
    }

    @Test
    void filterTermsCanBeManagedWithoutCodeAndTakeEffectAfterCommit() throws Exception {
        String word = randomWord();
        JsonNode seed = api.expect(api.get("/api/admin/review-filter-terms", admin), 200);
        assertTrue(strings(seed, "normalizedTerm").contains("salak"));

        assertEquals("PUBLISHED", writeReview("Bu ürün tam bir " + word + " işi olmuş, beğenmedim."));

        JsonNode created = api.expect(api.post("/api/admin/review-filter-terms",
                "{\"term\":\"" + word.toUpperCase() + "\",\"matchType\":\"WORD\"}", admin), 201);
        addedTerms.add(word);
        long termId = created.get("id").asLong();
        assertEquals(word, created.get("normalizedTerm").asString());
        assertEquals("WORD", created.get("matchType").asString());
        assertTrue(created.get("active").asBoolean());
        assertTrue(seed.get(0).get("active").asBoolean());

        // Önbellek, kayıt işlendikten hemen sonra temizlenir; 60 sn beklemeye gerek kalmaz.
        assertEquals("IN_REVIEW", writeReview("Bu ürün tam bir " + word + " işi olmuş, beğenmedim."));

        Response duplicate = api.post("/api/admin/review-filter-terms", "{\"term\":\"" + word + "\",\"matchType\":\"PREFIX\"}", admin);
        assertEquals(409, duplicate.status(), duplicate.raw());
        assertEquals("FILTER_TERM_EXISTS", duplicate.code());
        for (String bad : List.of("{\"term\":\"a\",\"matchType\":\"WORD\"}", "{\"term\":\"iki kelime\",\"matchType\":\"WORD\"}",
                "{\"term\":\"abc123\",\"matchType\":\"WORD\"}", "{\"term\":null,\"matchType\":\"WORD\"}",
                "{\"term\":\"kelime\",\"matchType\":\"YOK\"}", "{\"term\":\"kel\\u0000ime\",\"matchType\":\"WORD\"}")) {
            Response response = api.post("/api/admin/review-filter-terms", bad, admin);
            assertEquals(400, response.status(), bad + " → " + response.raw());
            assertFalse(response.code().isBlank());
        }

        assertEquals(204, api.delete("/api/admin/review-filter-terms/" + termId, admin).status());
        assertFalse(strings(api.expect(api.get("/api/admin/review-filter-terms", admin), 200), "normalizedTerm").contains(word));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_filter_terms WHERE id = ? AND NOT active",
                Integer.class, termId));
        assertEquals("PUBLISHED", writeReview("Bu ürün tam bir " + word + " işi olmuş, beğenmedim."));
        assertEquals(404, api.delete("/api/admin/review-filter-terms/" + termId, admin).status());

        JsonNode again = api.expect(api.post("/api/admin/review-filter-terms",
                "{\"term\":\"" + word + "\",\"matchType\":\"PREFIX\"}", admin), 201);
        assertEquals(termId, again.get("id").asLong());
        assertEquals("PREFIX", again.get("matchType").asString());
        assertEquals("IN_REVIEW", writeReview("Bu ürün tam bir " + word + "lar işi olmuş, beğenmedim."));

        List<String> termActions = audit.findAllByTargetTypeAndTargetIdOrderByIdAsc("REVIEW_FILTER_TERM",
                String.valueOf(termId)).stream().map(AdminAuditEntry::getAction).toList();
        assertEquals(List.of("REVIEW_FILTER_TERM_ADD", "REVIEW_FILTER_TERM_REMOVE", "REVIEW_FILTER_TERM_ADD"), termActions);
    }

    // ---- yardımcılar ----

    /** Yeni bir alıcıyla yeni bir ürüne yorum yazar, durumunu döner. */
    private String writeReview(String text) throws Exception {
        long target = data.product();
        long buyer = data.user("Yeni", "Alıcı");
        data.deliveredOrder(buyer, target);
        return api.expect(api.post("/api/products/" + target + "/reviews", api.body(3, text, "MASKED"), buyer), 201)
                .get("status").asString();
    }

    /** Testlere özgü, art arda aynı harf içermeyen (normalleştirici tekrarı sıkıştırır) rastgele kelime. */
    private static String randomWord() {
        StringBuilder word = new StringBuilder("zq");
        for (char c : UUID.randomUUID().toString().replace("-", "").substring(0, 8).toCharArray()) {
            char letter = (char) ('a' + Character.digit(c, 16));
            word.append(letter == word.charAt(word.length() - 1) ? 'x' : letter);
        }
        return word.toString();
    }

    private void recompute() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
    }

    private int ratingCount() throws Exception {
        return api.expect(api.get(summaryUrl(), null), 200).get("ratingCount").asInt();
    }

    private String status(long review) {
        return jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, review);
    }

    private List<String> actions(long review) {
        return audit.findAllByTargetTypeAndTargetIdOrderByIdAsc("PRODUCT_REVIEW", String.valueOf(review)).stream()
                .map(AdminAuditEntry::getAction).toList();
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asLong()));
        return ids;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(v -> values.add(v.asString()));
        return values;
    }

    private static List<String> strings(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(v -> values.add(v.get(field).asString()));
        return values;
    }

    private String summaryUrl() {
        return "/api/products/" + product + "/reviews/summary";
    }

    /** Admin A'yı görür, sahibi B'ye çevirir (durum yine IN_REVIEW): görülmeyen metin yayınlanamaz/reddedilemez. */
    @Test
    void textEditedAfterTheAdminSawItCannotBePublishedOrRejected() throws Exception {
        long customer = data.user("Ali", "Veli");
        data.deliveredOrder(customer, product);
        long review = api.expect(api.post("/api/products/" + product + "/reviews",
                "{\"rating\":4,\"text\":\"Beni 0532 123 45 67 numarasından arayın\",\"nameDisplay\":\"MASKED\"}", customer), 201)
                .get("id").asLong();
        JsonNode listed = api.expect(api.get("/api/admin/reviews?status=IN_REVIEW&productId=" + product, admin), 200)
                .get("items").get(0);
        String stale = listed.get("updatedAt").asString();
        api.expect(api.put("/api/reviews/" + review,
                "{\"rating\":4,\"text\":\"www.baska-site.com adresine bakın\",\"nameDisplay\":\"MASKED\"}", customer), 200);

        assertEquals("INVALID_TRANSITION", api.post(actionUrl(review, "publish"),
                "{\"expectedUpdatedAt\":\"" + stale + "\"}", admin).code());
        assertEquals("INVALID_TRANSITION", api.post(actionUrl(review, "reject"),
                "{\"reason\":\"LINK\",\"expectedUpdatedAt\":\"" + stale + "\"}", admin).code());
        assertEquals("INVALID_PARAMETER", api.post(actionUrl(review, "publish"), "{}", admin).code());
        assertEquals("IN_REVIEW", jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, review));

        // Yenilenen listedeki değerle (JSON'dan geldiği gibi) işlem geçer.
        String fresh = api.expect(api.get("/api/admin/reviews?status=IN_REVIEW&productId=" + product, admin), 200)
                .get("items").get(0).get("updatedAt").asString();
        api.expect(api.post(actionUrl(review, "publish"), "{\"expectedUpdatedAt\":\"" + fresh + "\"}", admin), 200);
    }

    /** Oy vermiş üye ve moderasyon yapmış (siparişsiz) admin silinebilir; sayılar ve kayıt doğru kalır. */
    @Test
    void voterAndModeratorAccountsCanBeDeleted() throws Exception {
        long review = data.review(product, data.user("Ali", "Veli"), 5, TEXT, "PUBLISHED");
        long voter = data.user("Oy", "Veren");
        long other = data.user("Diğer", "Üye");
        api.expect(api.put("/api/reviews/" + review + "/vote", "", voter), 200);
        api.expect(api.put("/api/reviews/" + review + "/vote", "", other), 200);
        long moderator = data.user("Can", "Yönetici", "ADMIN");
        api.expect(api.post(actionUrl(review, "hide"), "{\"note\":\"Deneme\"}", moderator), 200);
        api.expect(api.post(actionUrl(review, "restore"), "", moderator), 200);

        assertEquals(204, api.delete("/api/admin/users/" + voter, admin).status());
        assertEquals(204, api.delete("/api/admin/users/" + moderator, admin).status());

        assertEquals(1, jdbc.queryForObject("SELECT helpful_count FROM product_reviews WHERE id = ?", Integer.class, review));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_votes WHERE review_id = ?", Integer.class, review));
        assertEquals(moderator, jdbc.queryForObject("SELECT moderated_by FROM product_reviews WHERE id = ?", Long.class, review));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM admin_audit_log WHERE actor_user_id = ?", Integer.class, moderator));
    }

    @Test
    void userWithReviewsCannotBeDeletedAndKeepsVotes() throws Exception {
        long author = data.user("Ali", "Veli");
        data.review(product, author, 5, TEXT, "DELETED");
        long voted = data.review(product, data.user("Ece", "Can"), 5, TEXT, "PUBLISHED");
        api.expect(api.put("/api/reviews/" + voted + "/vote", "", author), 200);
        assertEquals(400, api.delete("/api/admin/users/" + author, admin).status());
        assertEquals(1, jdbc.queryForObject("SELECT helpful_count FROM product_reviews WHERE id = ?", Integer.class, voted));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_votes WHERE user_id = ?", Integer.class, author));
    }

    @Test
    void ownerCanDeleteReviewOfAnInactiveProductButNotEditIt() throws Exception {
        long author = data.user("Ali", "Veli");
        long review = data.review(product, author, 5, TEXT, "PUBLISHED");
        jdbc.update("UPDATE products SET active = false WHERE id = ?", product);
        assertEquals(404, api.put("/api/reviews/" + review,
                "{\"rating\":4,\"text\":null,\"nameDisplay\":\"MASKED\"}", author).status());
        assertEquals(204, api.delete("/api/reviews/" + review, author).status());
        assertEquals("DELETED", jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, review));
    }

    /** Oy verme ile silme aynı anda: kilitlenme ve 500 yok; sayı her zaman oylarla aynı. */
    @Test
    void votingWhileTheAccountIsBeingDeletedNeverDeadlocks() throws Exception {
        long review = data.review(product, data.user("Ali", "Veli"), 5, TEXT, "PUBLISHED");
        long second = data.review(product, data.user("Ece", "Can"), 5, TEXT, "PUBLISHED");
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < 10; i++) {
                long voter = data.user("Oy", "Veren");
                api.expect(api.put("/api/reviews/" + review + "/vote", "", voter), 200);
                var gate = new java.util.concurrent.CyclicBarrier(3);
                var a = pool.submit(() -> { gate.await(); return api.put("/api/reviews/" + second + "/vote", "", voter).status(); });
                var b = pool.submit(() -> { gate.await(); return api.delete("/api/reviews/" + review + "/vote", voter).status(); });
                var c = pool.submit(() -> { gate.await(); return api.delete("/api/admin/users/" + voter, admin).status(); });
                assertEquals(204, c.get());
                for (int status : List.of(a.get(), b.get())) {
                    assertTrue(List.of(200, 401, 403, 404).contains(status), "durum: " + status);
                }
            }
        }
        for (long id : List.of(review, second)) {
            assertEquals(0, jdbc.queryForObject("SELECT helpful_count FROM product_reviews WHERE id = ?", Integer.class, id));
        }
    }

    private static String actionUrl(long review, String action) {
        return "/api/admin/reviews/" + review + "/" + action;
    }
}
