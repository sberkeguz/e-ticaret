package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.config.ReviewBodyLimitFilter;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewApiClient.Response;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P5: yorum yazma, düzenleme, silme, /me ve /mine uçları. Gerçek filtre zinciriyle (MockMvc + Spring Security +
 * ReviewBodyLimitFilter) çalışır.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewWriteApiTest {
    private static final String RATING_MESSAGE = "Lütfen 1 ile 5 arasında puan verin.";
    private static final String HIDDEN_MESSAGE = "Bu değerlendirme yönetici tarafından yayından kaldırıldı.";
    private static final String CLEAN_TEXT = "Kumaşı kaliteli, beden tam oldu.";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;

    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    // ---- oluşturma ----

    @Test
    void cleanReviewIsPublishedWithOwnFields() throws Exception {
        long buyer = buyer("Berke", "Güz");

        JsonNode own = api.expect(create(product, api.body(4, CLEAN_TEXT, "MASKED"), buyer), 201);

        assertEquals(Set.of("id", "rating", "text", "displayName", "createdAt", "edited", "verifiedPurchase",
                "helpfulCount", "votedByMe", "mine", "status", "statusReason", "statusReasons", "nameDisplay"), fieldNames(own));
        assertEquals(4, own.get("rating").asInt());
        assertEquals(CLEAN_TEXT, own.get("text").asString());
        assertEquals("B**** G**", own.get("displayName").asString());
        assertEquals("PUBLISHED", own.get("status").asString());
        assertTrue(own.get("statusReason").isNull());
        assertEquals("MASKED", own.get("nameDisplay").asString());
        assertTrue(own.get("mine").asBoolean());
        assertTrue(own.get("verifiedPurchase").asBoolean());
        assertFalse(own.get("edited").asBoolean());
        assertEquals(0, own.get("helpfulCount").asInt());

        JsonNode summary = api.expect(api.get(summaryUrl(product), null), 200);
        assertEquals(1, summary.get("ratingCount").asInt());
        assertEquals(1, summary.get("textCount").asInt());
        JsonNode list = api.expect(api.get(listUrl(product), null), 200);
        assertEquals(own.get("id").asLong(), list.get("items").get(0).get("id").asLong());
    }

    @Test
    void invalidRatingsAreRejectedWithRatingMessage() throws Exception {
        long buyer = buyer("Berke", "Güz");
        List<String> bodies = List.of(
                "{\"rating\":0,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":6,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":-1,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":4.5,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":5.0,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":\"5\",\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":\"\",\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":null,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":true,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":[5],\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"rating\":99999999999,\"text\":null,\"nameDisplay\":\"MASKED\"}",
                "{\"text\":null,\"nameDisplay\":\"MASKED\"}");
        for (String body : bodies) {
            Response response = create(product, body, buyer);
            assertEquals(400, response.status(), body + " → " + response.raw());
            assertEquals("INVALID_RATING", response.code(), body);
            assertEquals(RATING_MESSAGE, response.body().get("message").asString(), body);
        }
        assertEquals(0, reviewCount(product));
    }

    @Test
    void textLengthIsCountedInCharactersAndCheckedBeforeSaving() throws Exception {
        long first = buyer("Berke", "Güz");
        Response tooLong = create(product, api.body(5, "a".repeat(2001), "MASKED"), first);
        assertEquals(400, tooLong.status(), tooLong.raw());
        assertEquals("INVALID_TEXT", tooLong.code());
        Response tooShort = create(product, api.body(5, "Çok iyi.", "MASKED"), first);
        assertEquals(400, tooShort.status(), tooShort.raw());
        assertEquals("INVALID_TEXT", tooShort.code());
        assertEquals(0, reviewCount(product));

        // 2000 emoji: 2000 karakter (4000 UTF-16 birimi) → kabul; 2001 → red.
        String emoji = "😀";
        assertEquals(400, create(product, api.body(5, emoji.repeat(2001), "MASKED"), first).status());
        JsonNode own = api.expect(create(product, api.body(5, emoji.repeat(2000), "MASKED"), first), 201);
        assertEquals(2000, own.get("text").asString().codePointCount(0, own.get("text").asString().length()));
    }

    @Test
    void whitespaceOnlyTextMeansNoText() throws Exception {
        long buyer = buyer("Berke", "Güz");

        JsonNode own = api.expect(create(product, api.body(3, "          \n\t   ", "MASKED"), buyer), 201);

        assertTrue(own.get("text").isNull());
        assertEquals("PUBLISHED", own.get("status").asString());
        assertNull(jdbc.queryForObject("SELECT body FROM product_reviews WHERE id = ?", String.class,
                own.get("id").asLong()));
        JsonNode summary = api.expect(api.get(summaryUrl(product), null), 200);
        assertEquals(1, summary.get("ratingCount").asInt());
        assertEquals(0, summary.get("textCount").asInt());
        assertEquals(0, api.expect(api.get(listUrl(product), null), 200).get("items").size());
    }

    @Test
    void textIsTrimmedAndControlCharactersAreRejected() throws Exception {
        long buyer = buyer("Berke", "Güz");
        for (String bad : List.of("Güzel ürün\u0000 aldım, memnunum.", "Güzel ürün\u0007 aldım, memnunum.",
                "Güzel ürün\u009B aldım, memnunum.", "Güzel ürün￿ aldım, memnunum.")) {
            Response response = create(product, api.body(5, bad, "MASKED"), buyer);
            assertEquals(400, response.status(), response.raw());
            assertEquals("INVALID_TEXT", response.code());
        }
        JsonNode own = api.expect(create(product,
                api.body(5, "  Güzel​ ürün,\n\taldım ve memnunum.  ", "MASKED"), buyer), 201);
        assertEquals("Güzel ürün,\n\taldım ve memnunum.", own.get("text").asString());
    }

    @Test
    void filteredReviewWaitsInReviewAndIsInvisibleToOthers() throws Exception {
        long buyer = buyer("Berke", "Güz");

        JsonNode own = api.expect(create(product,
                api.body(2, "Daha ucuzu www.ornek-dukkan.com adresinde var.", "INITIALS"), buyer), 201);

        assertEquals("IN_REVIEW", own.get("status").asString());
        assertTrue(own.get("statusReason").isNull());
        assertEquals("B. G.", own.get("displayName").asString());
        assertEquals("LINK", jdbc.queryForObject("SELECT filter_reasons FROM product_reviews WHERE id = ?",
                String.class, own.get("id").asLong()));
        assertEquals(0, api.expect(api.get(summaryUrl(product), null), 200).get("ratingCount").asInt());
        assertEquals(0, api.expect(api.get(listUrl(product), null), 200).get("items").size());
    }

    @Test
    void adminCannotReviewAndGetsCodedForbidden() throws Exception {
        long admin = data.user("Ada", "Yönetici", "ADMIN");
        Response response = create(product, api.body(5, CLEAN_TEXT, "MASKED"), admin);
        assertForbidden(response, "ADMIN_CANNOT_REVIEW");
    }

    @Test
    void anyoneCanWriteSeveralReviewsWithoutBuying() throws Exception {
        long stranger = data.user("Ali", "Veli");
        for (int i = 0; i < 7; i++) {
            api.expect(create(product, api.body(1 + i % 5, CLEAN_TEXT, "MASKED"), stranger), 201);
        }
        assertEquals(7, reviewCount(product));
        assertEquals(7, api.expect(api.get(summaryUrl(product), null), 200).get("ratingCount").asInt());
        JsonNode me = api.expect(api.get(meUrl(product), stranger), 200);
        assertEquals("CAN_REVIEW", me.get("eligibility").asString());
        assertTrue(me.get("review").isNull());
    }

    @Test
    @Disabled("SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11); şart geri açılırsa bu test de açılır")
    void buyersWithoutDeliveredOrderCannotReview() throws Exception {
        long stranger = data.user("Ali", "Veli");
        Response notPurchased = create(product, api.body(5, CLEAN_TEXT, "MASKED"), stranger);
        assertForbidden(notPurchased, "REVIEW_NOT_ELIGIBLE");
        assertEquals("Yalnızca bu ürünü satın alıp teslim alan müşteriler değerlendirme yapabilir.",
                notPurchased.body().get("message").asString());

        long waiting = data.user("Ayşe", "Kaya");
        data.order(waiting, product, "SHIPPED", "PAID");
        Response notDelivered = create(product, api.body(5, CLEAN_TEXT, "MASKED"), waiting);
        assertForbidden(notDelivered, "REVIEW_NOT_DELIVERED");
        assertEquals("Ürün teslim edildikten sonra değerlendirme yapabilirsiniz.",
                notDelivered.body().get("message").asString());

        long cancelled = data.user("Can", "Demir");
        data.order(cancelled, product, "CANCELLED", "REFUNDED");
        assertForbidden(create(product, api.body(5, CLEAN_TEXT, "MASKED"), cancelled), "REVIEW_NOT_ELIGIBLE");
        assertEquals(0, reviewCount(product));
    }

    @Test
    @Disabled("SINIRSIZ YORUM (sahip kararı 2026-12-11); tek yorum kuralı geri açılırsa bu test de açılır")
    void secondReviewOnSameProductIsConflict() throws Exception {
        long buyer = buyer("Berke", "Güz");
        api.expect(create(product, api.body(5, CLEAN_TEXT, "MASKED"), buyer), 201);

        Response second = create(product, api.body(1, null, "MASKED"), buyer);

        assertEquals(409, second.status(), second.raw());
        assertEquals("REVIEW_ALREADY_EXISTS", second.code());
        assertEquals("Bu ürünü zaten değerlendirdiniz. Mevcut değerlendirmenizi düzenleyebilirsiniz.",
                second.body().get("message").asString());
        assertEquals(1, reviewCount(product));
    }

    @Test
    void inactiveTestAndMissingProductsAreNotFound() throws Exception {
        long inactive = data.product(false, false);
        long testProduct = data.product(true, true);
        long buyer = data.user("Berke", "Güz");
        data.deliveredOrder(buyer, inactive);
        data.deliveredOrder(buyer, testProduct);

        for (long id : List.of(inactive, testProduct, Long.MAX_VALUE)) {
            Response response = create(id, api.body(5, CLEAN_TEXT, "MASKED"), buyer);
            assertEquals(404, response.status(), response.raw());
            assertEquals("RESOURCE_NOT_FOUND", response.code());
            assertEquals(404, api.get(meUrl(id), buyer).status());
        }
    }

    @Test
    void nameDisplayMustBeOneOfTheThreeOptions() throws Exception {
        long buyer = buyer("Berke", "Güz");
        for (String body : List.of(
                "{\"rating\":5,\"text\":null,\"nameDisplay\":\"ANON\"}",
                "{\"rating\":5,\"text\":null,\"nameDisplay\":\"xyz\"}",
                "{\"rating\":5,\"text\":null,\"nameDisplay\":null}",
                "{\"rating\":5,\"text\":null}")) {
            Response response = create(product, body, buyer);
            assertEquals(400, response.status(), body + " → " + response.raw());
            assertFalse(response.code().isBlank());
        }
        long noLastName = buyer("Berke", "");
        Response full = create(product, api.body(5, null, "FULL"), noLastName);
        assertEquals(400, full.status(), full.raw());
        assertEquals(0, reviewCount(product));
    }

    @Test
    void userWithoutNamesIsShownAsStoreCustomer() throws Exception {
        long buyer = buyer(null, null);
        JsonNode own = api.expect(create(product, api.body(5, null, "MASKED"), buyer), 201);
        assertEquals("Mağaza müşterisi", own.get("displayName").asString());
        assertEquals("MASKED", own.get("nameDisplay").asString());
    }

    @Test
    void malformedJsonAndOversizedBodyAreRejectedInRealFilterChain() throws Exception {
        long buyer = buyer("Berke", "Güz");
        Response malformed = create(product, "{\"rating\":5,", buyer);
        assertEquals(400, malformed.status(), malformed.raw());
        assertEquals("MALFORMED_REQUEST", malformed.code());

        String huge = api.body(5, "a".repeat(ReviewBodyLimitFilter.MAX_BODY_BYTES), "MASKED");
        Response tooBig = create(product, huge, buyer);
        assertEquals(400, tooBig.status(), tooBig.raw());
        assertEquals("MALFORMED_REQUEST", tooBig.code());
        assertEquals("İstek çok büyük.", tooBig.body().get("message").asString());
        Response tooBigPut = api.put("/api/reviews/1", huge, buyer);
        assertEquals(400, tooBigPut.status(), tooBigPut.raw());
        assertEquals(0, reviewCount(product));
    }

    @Test
    void guestCannotWrite() throws Exception {
        // Girişsiz istek uygulamanın genel giriş noktasından (authenticationEntryPoint) kodsuz 403 alır;
        // bu davranış yorumlara özgü değildir ve burada değiştirilmez.
        assertEquals(403, create(product, api.body(5, CLEAN_TEXT, "MASKED"), null).status());
        assertEquals(403, api.put(reviewUrl(1), api.body(5, CLEAN_TEXT, "MASKED"), null).status());
        assertEquals(403, api.delete(reviewUrl(1), null).status());
        assertEquals(403, api.get("/api/reviews/mine", null).status());
        assertEquals(403, api.get(meUrl(product), null).status());
        assertEquals(0, reviewCount(product));
    }

    // ---- düzenleme ----

    @Test
    void editWritesRevisionMarksEditedAndRefilters() throws Exception {
        long buyer = buyer("Berke", "Güz");
        JsonNode created = api.expect(create(product, api.body(5, CLEAN_TEXT, "MASKED"), buyer), 201);
        long id = created.get("id").asLong();

        JsonNode edited = api.expect(api.put(reviewUrl(id),
                api.body(2, "Fiyatı için bana 0532 123 45 67 numarasından yazın.", "FULL"), buyer), 200);

        assertEquals(id, edited.get("id").asLong());
        assertEquals(2, edited.get("rating").asInt());
        assertEquals("IN_REVIEW", edited.get("status").asString());
        assertEquals("Berke Güz", edited.get("displayName").asString());
        assertEquals("FULL", edited.get("nameDisplay").asString());
        assertTrue(edited.get("edited").asBoolean());
        Map<String, Object> revision = jdbc.queryForMap(
                "SELECT rating, body, display_name, display_name_mode, status FROM product_review_revisions WHERE review_id = ?", id);
        assertEquals(5, ((Number) revision.get("rating")).intValue());
        assertEquals(CLEAN_TEXT, revision.get("body"));
        assertEquals("B**** G**", revision.get("display_name"));
        assertEquals("MASKED", revision.get("display_name_mode"));
        assertEquals("PUBLISHED", revision.get("status"));
        assertEquals("CONTACT", jdbc.queryForObject("SELECT filter_reasons FROM product_reviews WHERE id = ?",
                String.class, id));
        assertEquals(0, api.expect(api.get(summaryUrl(product), null), 200).get("ratingCount").asInt());

        JsonNode clean = api.expect(api.put(reviewUrl(id), api.body(3, "Biraz düşündükten sonra fikrim değişti.", "MASKED"), buyer), 200);
        assertEquals("PUBLISHED", clean.get("status").asString());
        assertNull(jdbc.queryForObject("SELECT filter_reasons FROM product_reviews WHERE id = ?", String.class, id));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM product_review_revisions WHERE review_id = ?",
                Integer.class, id));
        JsonNode summary = api.expect(api.get(summaryUrl(product), null), 200);
        assertEquals(1, summary.get("ratingCount").asInt());
        assertEquals("3.0", summary.get("averageRating").asString());
        assertTrue(api.expect(api.get(listUrl(product), null), 200).get("items").get(0).get("edited").asBoolean());
    }

    @Test
    void rejectedReviewCanBeEditedAndPassesFilterAgain() throws Exception {
        long buyer = buyer("Berke", "Güz");
        long id = data.review(product, buyer, 1, "Satıcıya www.ornek.com üzerinden yazın.", "REJECTED");
        jdbc.update("UPDATE product_reviews SET reject_reason = 'LINK' WHERE id = ?", id);
        // SINIRSIZ YORUM: /me tek bir yorumu döndürmez.

        JsonNode edited = api.expect(api.put(reviewUrl(id), api.body(2, CLEAN_TEXT, "MASKED"), buyer), 200);

        assertEquals("PUBLISHED", edited.get("status").asString());
        assertNull(jdbc.queryForObject("SELECT reject_reason FROM product_reviews WHERE id = ?", String.class, id));
        assertEquals(1, api.expect(api.get(summaryUrl(product), null), 200).get("ratingCount").asInt());
    }

    @Test
    void inReviewReviewWithoutTextIsPublishedOnEdit() throws Exception {
        long buyer = buyer("Berke", "Güz");
        long id = data.review(product, buyer, 1, "Satıcıya www.ornek.com üzerinden yazın.", "IN_REVIEW");

        JsonNode edited = api.expect(api.put(reviewUrl(id), api.body(4, "   ", "MASKED"), buyer), 200);

        assertEquals("PUBLISHED", edited.get("status").asString());
        assertTrue(edited.get("text").isNull());
    }

    @Test
    void hiddenReviewCannotBeEdited() throws Exception {
        long buyer = buyer("Berke", "Güz");
        long id = data.review(product, buyer, 1, "Gizlenmiş bir değerlendirme metni.", "HIDDEN");

        Response response = api.put(reviewUrl(id), api.body(5, CLEAN_TEXT, "MASKED"), buyer);

        assertEquals(409, response.status(), response.raw());
        assertEquals("REVIEW_HIDDEN_BY_ADMIN", response.code());
        assertEquals(HIDDEN_MESSAGE, response.body().get("message").asString());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM product_review_revisions WHERE review_id = ?",
                Integer.class, id));
        // SINIRSIZ YORUM: /me tek bir yorumu döndürmez.
    }

    @Test
    void othersCannotEditOrDeleteAndAdminIsNotOwner() throws Exception {
        long owner = buyer("Berke", "Güz");
        long id = api.expect(create(product, api.body(5, CLEAN_TEXT, "MASKED"), owner), 201).get("id").asLong();
        long other = buyer("Ali", "Veli");
        long admin = data.user("Ada", "Yönetici", "ADMIN");

        for (long actor : List.of(other, admin)) {
            assertForbidden(api.put(reviewUrl(id), api.body(1, CLEAN_TEXT, "MASKED"), actor), "REVIEW_FORBIDDEN");
            assertForbidden(api.delete(reviewUrl(id), actor), "REVIEW_FORBIDDEN");
        }
        assertEquals(5, jdbc.queryForObject("SELECT rating FROM product_reviews WHERE id = ?", Integer.class, id));
        assertEquals(404, api.put(reviewUrl(Long.MAX_VALUE), api.body(1, null, "MASKED"), owner).status());
        assertEquals(404, api.delete(reviewUrl(Long.MAX_VALUE), owner).status());
        assertEquals(400, api.delete("/api/reviews/abc", owner).status());
    }

    @Test
    void reviewCanStillBeEditedAfterOrderIsCancelled() throws Exception {
        long buyer = data.user("Berke", "Güz");
        long order = data.deliveredOrder(buyer, product);
        long id = api.expect(create(product, api.body(5, CLEAN_TEXT, "MASKED"), buyer), 201).get("id").asLong();
        jdbc.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", order);

        JsonNode edited = api.expect(api.put(reviewUrl(id), api.body(4, CLEAN_TEXT + " Yine de iade ettim.", "MASKED"), buyer), 200);

        assertEquals(4, edited.get("rating").asInt());
        assertFalse(edited.get("verifiedPurchase").asBoolean());
    }

    // ---- silme ----

    @Test
    void deleteIsSoftUpdatesCountsAndAllowsANewReview() throws Exception {
        long buyer = buyer("Berke", "Güz");
        long id = api.expect(create(product, api.body(5, CLEAN_TEXT, "MASKED"), buyer), 201).get("id").asLong();

        Response deleted = api.delete(reviewUrl(id), buyer);

        assertEquals(204, deleted.status(), deleted.raw());
        Map<String, Object> row = jdbc.queryForMap("SELECT status, deleted_at, body FROM product_reviews WHERE id = ?", id);
        assertEquals("DELETED", row.get("status"));
        assertNotNull(row.get("deleted_at"));
        assertEquals(CLEAN_TEXT, row.get("body"));
        assertEquals(0, api.expect(api.get(summaryUrl(product), null), 200).get("ratingCount").asInt());
        assertEquals("CAN_REVIEW", api.expect(api.get(meUrl(product), buyer), 200).get("eligibility").asString());
        assertEquals(404, api.delete(reviewUrl(id), buyer).status());
        assertEquals(404, api.put(reviewUrl(id), api.body(3, null, "MASKED"), buyer).status());

        JsonNode again = api.expect(create(product, api.body(3, null, "MASKED"), buyer), 201);
        assertTrue(again.get("id").asLong() != id);
        assertEquals(2, reviewCount(product));
    }

    @Test
    void hiddenAndInReviewReviewsCanBeDeletedAndTheNewOneIsFilteredAgain() throws Exception {
        long buyer = buyer("Berke", "Güz");
        long hidden = data.review(product, buyer, 1, "Gizlenmiş bir değerlendirme metni.", "HIDDEN");

        assertEquals(204, api.delete(reviewUrl(hidden), buyer).status());

        JsonNode again = api.expect(create(product, api.body(1, "Satıcıya www.ornek.com üzerinden yazın.", "MASKED"), buyer), 201);
        assertEquals("IN_REVIEW", again.get("status").asString());
        assertEquals(204, api.delete(reviewUrl(again.get("id").asLong()), buyer).status());
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM product_reviews WHERE product_id = ? AND status <> 'DELETED'", Integer.class, product));
    }

    // ---- /me ve /mine ----

    @Test
    void meReportsEligibilityAndNameOptions() throws Exception {
        long buyer = buyer("Berke Can", "Güz");
        JsonNode me = api.expect(api.get(meUrl(product), buyer), 200);
        assertEquals("CAN_REVIEW", me.get("eligibility").asString());
        assertTrue(me.get("review").isNull());
        assertEquals("Berke Can Güz", me.get("nameOptions").get("FULL").asString());
        assertEquals("B**** C** G**", me.get("nameOptions").get("MASKED").asString());
        assertEquals("B. C. G.", me.get("nameOptions").get("INITIALS").asString());

        api.expect(create(product, api.body(4, CLEAN_TEXT, "INITIALS"), buyer), 201);
        JsonNode after = api.expect(api.get(meUrl(product), buyer), 200);
        assertEquals("CAN_REVIEW", after.get("eligibility").asString()); // tek yorum kuralında ALREADY_REVIEWED
        assertTrue(after.get("review").isNull());
        // Sınırsız yorum: kullanıcının bütün aktif yorumları döner (yeni olan önce); başkasınınki ve silinen dönmez.
        assertEquals(1, after.get("reviews").size());
        long rejected = data.review(product, buyer, 1, "Reddedilmiş bir değerlendirme metni.", "REJECTED");
        data.review(product, buyer, 1, "Silinmiş bir değerlendirme metni.", "DELETED");
        data.review(product, data.user("Ece", "Su"), 5, "Başkasının değerlendirme metni.", "PUBLISHED");
        JsonNode own = api.expect(api.get(meUrl(product), buyer), 200).get("reviews");
        assertEquals(2, own.size());
        assertEquals(rejected, own.get(0).get("id").asLong());
        assertEquals("REJECTED", own.get(0).get("status").asString());
        assertEquals(CLEAN_TEXT, own.get(1).get("text").asString());

        long waiting = data.user("Ayşe", "");
        data.order(waiting, product, "PREPARING", "PAID");
        JsonNode notDelivered = api.expect(api.get(meUrl(product), waiting), 200);
        assertEquals("CAN_REVIEW", notDelivered.get("eligibility").asString());
        assertTrue(notDelivered.get("nameOptions").get("FULL").isNull());

        assertEquals("CAN_REVIEW",
                api.expect(api.get(meUrl(product), data.user("Ali", "Veli")), 200).get("eligibility").asString());
        assertEquals("ADMIN", api.expect(api.get(meUrl(product), data.user("Ada", "Yönetici", "ADMIN")), 200)
                .get("eligibility").asString());
    }

    @Test
    void mineListsActiveReviewsOfTheUserOnly() throws Exception {
        long buyer = buyer("Berke", "Güz");
        long second = data.product();
        data.deliveredOrder(buyer, second);
        long a = api.expect(create(product, api.body(4, null, "MASKED"), buyer), 201).get("id").asLong();
        long b = data.review(second, buyer, 2, "Gizlenmiş bir değerlendirme metni.", "HIDDEN");
        long other = buyer("Ali", "Veli");
        api.expect(create(product, api.body(1, null, "MASKED"), other), 201);
        long deleted = data.product();
        data.review(deleted, buyer, 3, null, "DELETED");

        JsonNode mine = api.expect(api.get("/api/reviews/mine", buyer), 200);

        assertEquals(2, mine.size());
        Set<String> rows = new HashSet<>();
        mine.forEach(row -> {
            assertEquals(Set.of("productId", "reviewId", "status"), fieldNames(row));
            rows.add(row.get("productId").asLong() + ":" + row.get("reviewId").asLong() + ":" + row.get("status").asString());
        });
        assertEquals(Set.of(product + ":" + a + ":PUBLISHED", second + ":" + b + ":HIDDEN"), rows);
    }

    @Test
    @Disabled("SINIRSIZ YORUM (sahip kararı 2026-12-11): yazma sınırı yok; sınır geri gelirse bu test de açılır")
    void writesAreRateLimitedPerUser() throws Exception {
        long buyer = buyer("Berke", "Güz");
        long id = api.expect(create(product, api.body(5, null, "MASKED"), buyer), 201).get("id").asLong();
        for (int i = 0; i < 4; i++) {
            api.expect(api.put(reviewUrl(id), api.body(1 + i, null, "MASKED"), buyer), 200);
        }

        Response limited = api.put(reviewUrl(id), api.body(5, null, "MASKED"), buyer);

        assertEquals(429, limited.status(), limited.raw());
        assertEquals("RATE_LIMITED", limited.code());
        assertEquals("Çok fazla işlem yaptınız, lütfen biraz bekleyin.", limited.body().get("message").asString());
        assertEquals(4, jdbc.queryForObject("SELECT rating FROM product_reviews WHERE id = ?", Integer.class, id));
    }

    // ---- yardımcılar ----

    private long buyer(String firstName, String lastName) {
        long id = data.user(firstName, lastName);
        data.deliveredOrder(id, product);
        return id;
    }

    private Response create(long productId, String body, Long userId) throws Exception {
        return api.post(listUrl(productId), body, userId);
    }

    private int reviewCount(long productId) {
        return jdbc.queryForObject("SELECT count(*) FROM product_reviews WHERE product_id = ?", Integer.class, productId);
    }

    private static void assertForbidden(Response response, String code) {
        assertEquals(403, response.status(), response.raw());
        assertEquals(code, response.code());
        assertFalse(response.body().get("message").asString().isBlank());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.propertyNames().forEach(names::add);
        return names;
    }

    private static String listUrl(long productId) {
        return "/api/products/" + productId + "/reviews";
    }

    private static String summaryUrl(long productId) {
        return "/api/products/" + productId + "/reviews/summary";
    }

    private static String meUrl(long productId) {
        return "/api/products/" + productId + "/reviews/me";
    }

    private static String reviewUrl(long id) {
        return "/api/reviews/" + id;
    }
}
