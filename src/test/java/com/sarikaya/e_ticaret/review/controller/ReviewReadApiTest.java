package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * P6: mağaza okuma uçları. Misafir açık (yalnızca GET); yalnızca PUBLISHED ve metinli yorumlar listelenir;
 * sayfalama anahtar kümesiyle (keyset) yapılır, eşitlikte yeni olan önce gelir.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewReadApiTest {
    private static final Instant T0 = Instant.parse("2026-11-01T10:00:00Z");

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private ReviewStatsService stats;
    @Autowired private PlatformTransactionManager transactionManager;

    private final JsonMapper json = JsonMapper.builder().build();
    private ReviewTestData data;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    // ------------------------------------------------------------------ özet

    @Test
    void guestSeesSummaryOfPublishedReviewsOnly() throws Exception {
        review(5, "Harika ürün, çok taze.", "PUBLISHED", 0);
        review(5, null, "PUBLISHED", 1);
        review(4, "Güzel ama biraz pahalı.", "PUBLISHED", 2);
        review(1, null, "PUBLISHED", 3);
        review(3, "Gizlenen yorumun metni.", "HIDDEN", 4);
        review(2, "İncelemedeki yorum metni.", "IN_REVIEW", 5);
        recompute();

        JsonNode summary = read(get(summaryUrl(product)), 200);

        assertEquals(4, summary.get("ratingCount").asInt());
        assertEquals(2, summary.get("textCount").asInt());
        assertEquals("3.8", summary.get("averageRating").asString()); // 15 / 4 = 3,75 → 3,8 (HALF_UP)
        JsonNode distribution = summary.get("distribution");
        assertEquals(List.of(1, 0, 0, 1, 2), List.of(distribution.get("1").asInt(), distribution.get("2").asInt(),
                distribution.get("3").asInt(), distribution.get("4").asInt(), distribution.get("5").asInt()));
        assertTrue(summary.get("aiSummary").isNull());
    }

    @Test
    void summaryWithoutReviewsHasNoAverage() throws Exception {
        JsonNode summary = read(get(summaryUrl(product)), 200);

        assertEquals(0, summary.get("ratingCount").asInt());
        assertEquals(0, summary.get("textCount").asInt());
        assertTrue(summary.get("averageRating").isNull());
        assertEquals(0, summary.get("distribution").get("5").asInt());
    }

    @Test
    void averageIsRoundedHalfUpToOneDecimal() throws Exception {
        review(5, null, "PUBLISHED", 0);
        review(4, null, "PUBLISHED", 1);
        review(4, null, "PUBLISHED", 2);
        review(4, null, "PUBLISHED", 3);
        recompute(); // 17 / 4 = 4,25 → 4,3

        assertEquals("4.3", read(get(summaryUrl(product)), 200).get("averageRating").asString());
    }

    // ------------------------------------------------------------------ liste

    @Test
    void guestListShowsOnlyPublishedTextReviewsWithContractFieldsOnly() throws Exception {
        long text = review(5, "Harika ürün, çok taze.", "PUBLISHED", 0);
        review(4, null, "PUBLISHED", 1);
        review(3, "Gizlenen yorumun metni.", "HIDDEN", 2);
        review(2, "İncelemedeki yorum metni.", "IN_REVIEW", 3);
        review(2, "Reddedilen yorumun metni.", "REJECTED", 4);
        review(1, "Silinen yorumun metni.", "DELETED", 5);

        JsonNode page = read(get(listUrl(product)), 200);

        assertEquals(1, page.get("items").size());
        JsonNode item = page.get("items").get(0);
        assertEquals(text, item.get("id").asLong());
        assertEquals(Set.of("id", "rating", "text", "displayName", "createdAt", "edited", "verifiedPurchase",
                "helpfulCount", "votedByMe", "mine"), fieldNames(item));
        assertEquals("Harika ürün, çok taze.", item.get("text").asString());
        assertEquals("B**** G**", item.get("displayName").asString());
        assertFalse(item.get("mine").asBoolean());
        assertFalse(item.get("votedByMe").asBoolean());
        assertFalse(item.get("edited").asBoolean());
        assertTrue(page.get("nextCursor").isNull());
    }

    @Test
    void htmlIsReturnedAsPlainData() throws Exception {
        review(5, "<script>alert(1)</script> güzel", "PUBLISHED", 0);

        assertEquals("<script>alert(1)</script> güzel",
                read(get(listUrl(product)), 200).get("items").get(0).get("text").asString());
    }

    @Test
    void sortOrdersPutNewerFirstOnTies() throws Exception {
        // created_at: a ile b aynı anda; b'nin id'si büyük olduğu için "daha yeni" sayılır.
        long a = review(3, "Üç yıldızlık metin a.", "PUBLISHED", 0);
        long b = review(3, "Üç yıldızlık metin b.", "PUBLISHED", 0);
        long c = review(5, "Beş yıldızlık metin c.", "PUBLISHED", 1);
        long d = review(1, "Bir yıldızlık metin d.", "PUBLISHED", 2);
        long e = review(5, "Beş yıldızlık metin e.", "PUBLISHED", 3);
        jdbc.update("UPDATE product_reviews SET helpful_count = 2 WHERE id IN (?, ?)", a, d);

        assertEquals(List.of(e, d, c, b, a), ids("newest"));
        assertEquals(List.of(e, c, b, a, d), ids("highest"));
        assertEquals(List.of(d, b, a, e, c), ids("lowest"));
        assertEquals(List.of(d, a, e, c, b), ids("helpful"));
        assertEquals(ids("newest"), idsOf(read(get(listUrl(product)), 200))); // varsayılan: en yeni
    }

    @Test
    void starFilterNarrowsTheList() throws Exception {
        review(5, "Beş yıldızlık metin bir.", "PUBLISHED", 0);
        long four = review(4, "Dört yıldızlık metin bir.", "PUBLISHED", 1);

        assertEquals(List.of(four), idsOf(read(get(listUrl(product) + "?star=4"), 200)));
        read(get(listUrl(product) + "?star=6"), 400);
        read(get(listUrl(product) + "?star=x"), 400);
    }

    @Test
    void keysetPagingHasNoDuplicatesOrGapsEvenWhenNewReviewsArrive() throws Exception {
        for (String sort : List.of("newest", "highest", "lowest")) {
            long sortProduct = data.product();
            List<Long> original = new ArrayList<>();
            for (int i = 0; i < 7; i++) {
                original.add(review(sortProduct, i % 5 + 1, "Sayfalama yorumu numara " + i, "PUBLISHED", i));
            }

            List<Long> seen = new ArrayList<>();
            JsonNode page = read(get(listUrl(sortProduct) + "?size=3&sort=" + sort), 200);
            seen.addAll(idsOf(page));
            // İlk sayfadan sonra her sıralamada en üste girecek yeni yorumlar gelir.
            review(sortProduct, 5, "Araya giren yeni yorum bir", "PUBLISHED", 100);
            review(sortProduct, 1, "Araya giren yeni yorum iki", "PUBLISHED", 101);
            while (!page.get("nextCursor").isNull()) {
                page = read(get(listUrl(sortProduct) + "?size=3&sort=" + sort + "&cursor="
                        + page.get("nextCursor").asString()), 200);
                seen.addAll(idsOf(page));
            }

            for (Long id : original) {
                assertEquals(1, seen.stream().filter(id::equals).count(), sort + ": " + id + " → " + seen);
            }
            assertEquals(seen.size(), new HashSet<>(seen).size(), sort + " tekrar var: " + seen);
        }
    }

    @Test
    void cursorFromAnotherSortOrGarbageIsRejected() throws Exception {
        for (int i = 0; i < 3; i++) {
            review(i + 1, "Sayfalama yorumu numara " + i, "PUBLISHED", i);
        }
        String cursor = read(get(listUrl(product) + "?size=1&sort=newest"), 200).get("nextCursor").asString();

        read(get(listUrl(product) + "?sort=highest&cursor=" + cursor), 400);
        read(get(listUrl(product) + "?cursor=bozuk"), 400);
        read(get(listUrl(product) + "?sort=random"), 400);
    }

    @Test
    void pageSizeIsClamped() throws Exception {
        for (int i = 0; i < 12; i++) {
            review(4, "Sayfa boyu yorumu " + i, "PUBLISHED", i);
        }
        assertEquals(10, read(get(listUrl(product)), 200).get("items").size());
        assertEquals(1, read(get(listUrl(product) + "?size=0"), 200).get("items").size());
        assertEquals(12, read(get(listUrl(product) + "?size=1000"), 200).get("items").size());
    }

    @Test
    void signedInUserSeesMineAndOwnVote() throws Exception {
        long author = data.user("Berke", "Güz");
        long voter = data.user("Ayşe", "Kaya");
        long own = review(product, author, 5, "Benim yorumum burada.", "PUBLISHED", 0);
        long other = review(product, data.user("Ali", "Veli"), 4, "Başkasının yorumu burada.", "PUBLISHED", 1);
        jdbc.update("INSERT INTO review_votes (review_id, user_id) VALUES (?, ?)", other, voter);
        jdbc.update("UPDATE product_reviews SET helpful_count = 1 WHERE id = ?", other);

        JsonNode asAuthor = read(get(listUrl(product)).with(user(users.findById(author).orElseThrow())), 200);
        assertTrue(item(asAuthor, own).get("mine").asBoolean());
        assertFalse(item(asAuthor, other).get("mine").asBoolean());

        JsonNode asVoter = read(get(listUrl(product)).with(user(users.findById(voter).orElseThrow())), 200);
        assertTrue(item(asVoter, other).get("votedByMe").asBoolean());
        assertEquals(1, item(asVoter, other).get("helpfulCount").asInt());
        assertFalse(item(asVoter, own).get("votedByMe").asBoolean());
    }

    @Test
    void verifiedPurchaseBadgeFollowsTheOrderState() throws Exception {
        long buyer = data.user("Ali", "Veli");
        long orderId = data.deliveredOrder(buyer, product);
        long reviewId = review(product, buyer, 5, "Satın alıp yazdım bunu.", "PUBLISHED", 0);
        long stranger = review(product, data.user("Ayşe", "Kaya"), 4, "Satın almadan yazıldı.", "PUBLISHED", 1);

        JsonNode page = read(get(listUrl(product)), 200);
        assertTrue(item(page, reviewId).get("verifiedPurchase").asBoolean());
        assertFalse(item(page, stranger).get("verifiedPurchase").asBoolean());

        jdbc.update("UPDATE payments SET status = 'REFUNDED' WHERE order_id = ?", orderId);
        assertFalse(item(read(get(listUrl(product)), 200), reviewId).get("verifiedPurchase").asBoolean());
    }

    @Test
    void editedFlagComesFromEditTime() throws Exception {
        long id = review(5, "Düzenlenmiş bir yorum.", "PUBLISHED", 0);
        jdbc.update("UPDATE product_reviews SET edited_at = now() WHERE id = ?", id);

        assertTrue(read(get(listUrl(product)), 200).get("items").get(0).get("edited").asBoolean());
    }

    @Test
    void hiddenTestInactiveAndMissingProductsAre404AndBadIdIs400() throws Exception {
        long testProduct = data.product(true, true);
        long inactive = data.product(false, false);

        for (long id : new long[]{testProduct, inactive, 999_999_999L}) {
            assertEquals("RESOURCE_NOT_FOUND", read(get(listUrl(id)), 404).get("code").asString());
            read(get(summaryUrl(id)), 404);
        }
        read(get("/api/products/abc/reviews"), 400);

        long admin = data.user("Yönetici", "Bey", "ADMIN");
        read(get(listUrl(testProduct)).with(user(users.findById(admin).orElseThrow())), 200);
    }

    // ------------------------------------------------------------------ yardımcılar

    private long review(int rating, String body, String status, int minutesAfterT0) {
        return review(product, data.user("Yazan", "Kişi"), rating, body, status, minutesAfterT0);
    }

    private long review(long productId, long userId, int rating, String body, String status, int minutesAfterT0) {
        long id = data.review(productId, userId, rating, body, status);
        jdbc.update("UPDATE product_reviews SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.from(T0.plusSeconds(60L * minutesAfterT0)), id);
        return id;
    }

    private long review(long productId, int rating, String body, String status, int minutesAfterT0) {
        return review(productId, data.user("Yazan", "Kişi"), rating, body, status, minutesAfterT0);
    }

    private void recompute() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
    }

    private List<Long> ids(String sort) throws Exception {
        return idsOf(read(get(listUrl(product) + "?sort=" + sort), 200));
    }

    private static List<Long> idsOf(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asLong()));
        return ids;
    }

    private static JsonNode item(JsonNode page, long id) {
        for (JsonNode item : page.get("items")) {
            if (item.get("id").asLong() == id) {
                return item;
            }
        }
        throw new AssertionError("listede yok: " + id);
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.propertyNames().forEach(names::add);
        return names;
    }

    private JsonNode read(MockHttpServletRequestBuilder request, int status) throws Exception {
        var result = mvc.perform(request).andReturn().getResponse();
        assertEquals(status, result.getStatus(), result.getContentAsString());
        return json.readTree(result.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String listUrl(long productId) {
        return "/api/products/" + productId + "/reviews";
    }

    private static String summaryUrl(long productId) {
        return "/api/products/" + productId + "/reviews/summary";
    }
}
