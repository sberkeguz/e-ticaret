package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Yorum analizi: çelişki kuralı (ortalamadan çıkarma / admin kuyruğu), admin kararları, konular (mağaza süzgeci,
 * kapatma, birleştirme, düzeltme), yapay zekâ konu önerisi ve istek gönderici.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewAnalysisIntegrationTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate named;
    @Autowired private ReviewAnalysisHandler handler;
    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;

    private final JsonMapper json = JsonMapper.builder().build();
    /** application.properties review-ai.analysis.expected-model varsayılanı. */
    private static final String EXPECTED_MODEL = "duygu-v2b-3y+celiski-v7+konu-v9+kufur-v2";
    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;
    private long admin;
    private final List<Long> topics = new ArrayList<>();
    private final List<String> codes = new ArrayList<>();

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
        admin = data.user("Yönetici", "Kişi", "ADMIN");
        for (int i = 0; i < 3; i++) {
            String code = "T-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
            codes.add(code);
            topics.add(jdbc.queryForObject("INSERT INTO review_topics (code, name, origin) VALUES (?, ?, 'SEED') RETURNING id",
                    Long.class, code, "Test konu " + code));
        }
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
        jdbc.update("UPDATE review_topics SET merged_into = NULL WHERE code LIKE 'T-%' OR code LIKE 'AI-%'");
        jdbc.update("DELETE FROM product_review_topics WHERE topic_id IN (SELECT id FROM review_topics WHERE code LIKE 'T-%' OR origin = 'AI')");
        jdbc.update("DELETE FROM product_question_topics WHERE topic_id IN (SELECT id FROM review_topics WHERE code LIKE 'T-%' OR origin = 'AI')");
        jdbc.update("DELETE FROM review_topics WHERE code LIKE 'T-%' OR origin = 'AI'");
        topics.clear();
        codes.clear();
    }

    @Test
    void ruleMatchesOwnerDecision() {
        assertEquals("QUEUE", ReviewAnalysisHandler.mismatchState(5, true, true)); // otomatik çıkarma yok
        assertEquals("QUEUE", ReviewAnalysisHandler.mismatchState(1, true, false));
        assertEquals("QUEUE", ReviewAnalysisHandler.mismatchState(4, false, true));
        assertEquals("OK", ReviewAnalysisHandler.mismatchState(2, false, false));
        assertEquals("QUEUE", ReviewAnalysisHandler.mismatchState(3, false, true));
        assertEquals("QUEUE", ReviewAnalysisHandler.mismatchState(3, true, false)); // 3 yıldızda uç metin (2026-12-09)
        assertEquals("OK", ReviewAnalysisHandler.mismatchState(3, false, false));
    }

    @Test
    void threeStarsWithExtremeTextGoesToQueueAndStillCounts() throws Exception {
        // Sahip kararı 2026-12-09: orta puan + çok olumsuz metin anlamsız; servis bunu sentimentMismatch olarak bildirir.
        long r = review(3, "Rezalet, kutudan kırık çıktı, paramı çöpe attım.");
        handler.handle(analyzed(r, true, false, List.of()));
        assertEquals("QUEUE", state(r));
        assertEquals(1, summary().get("ratingCount").asInt()); // admin karar verene kadar sayılır
        assertEquals(1, mismatches("QUEUE").get("total").asInt());
    }

    @Test
    void bothModelsAgreeStillGoesToQueueAndCountsUntilAdminDecides() throws Exception {
        long good = review(5, "Harika ürün, çok memnun kaldım.");
        long odd = review(5, "Berbat, ilk gün bozuldu, çöpe attım.");
        assertEquals(2, summary().get("ratingCount").asInt());

        handler.handle(analyzed(odd, true, true, List.of()));

        assertEquals("QUEUE", state(odd));
        assertEquals(2, summary().get("ratingCount").asInt()); // admin karar verene kadar sayılır
        assertEquals(1, mismatches("QUEUE").get("total").asInt());
        assertEquals(0, mismatches("EXCLUDED").get("total").asInt());
        assertEquals(2, list("").get("items").size());

        decide(odd, "MISMATCH", 200);
        JsonNode s = summary();
        assertEquals(1, s.get("ratingCount").asInt());
        assertEquals(2, s.get("textCount").asInt()); // metin yayında kalır
        assertEquals("ADMIN_MISMATCH", state(odd));
        assertEquals(1, summary().get("distribution").get("5").asInt());
        assertEquals(0, mismatches("QUEUE").get("total").asInt());
        assertEquals("NONE", state(good)); // analiz edilmeyen yorum
    }

    @Test
    void oneModelSaysMismatchGoesToQueueAndStillCounts() throws Exception {
        long r = review(1, "Çok güzel ürün, tavsiye ederim.");
        handler.handle(analyzed(r, true, false, List.of()));
        assertEquals("QUEUE", state(r));
        assertEquals(1, summary().get("ratingCount").asInt());
        JsonNode queue = mismatches("QUEUE");
        assertEquals(1, queue.get("total").asInt());
        assertEquals(r, queue.get("items").get(0).get("reviewId").asLong());
        assertFalse(queue.toString().contains("Yönetici")); // yazar bilgisi yok

        decide(r, "MISMATCH", 200);
        assertEquals("ADMIN_MISMATCH", state(r));
        assertEquals(0, summary().get("ratingCount").asInt());
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM review_ai_feedback WHERE review_id = ? AND kind = 'MISMATCH' AND label = 'C'",
                Integer.class, r));
        // Aynı metin için yeniden gelen model sonucu admin kararını ezmez.
        handler.handle(analyzed(r, false, false, List.of()));
        assertEquals("ADMIN_MISMATCH", state(r));
    }

    @Test
    void staleResultIgnoredAndEditBringsStarsBack() throws Exception {
        long r = review(5, "Berbat ürün, almayın.");
        String oldHash = hash(r);
        handler.handle(analyzed(r, true, true, List.of()));
        assertEquals(1, summary().get("ratingCount").asInt()); // kuyrukta: admin karar verene kadar sayılır
        decide(r, "MISMATCH", 200);
        assertEquals(0, summary().get("ratingCount").asInt());

        jdbc.update("UPDATE product_reviews SET body = 'Sonradan düzelttim, gayet iyi.' WHERE id = ?", r);
        recompute();
        assertEquals(1, summary().get("ratingCount").asInt()); // karar eski metne ait: yeniden sayılır

        handler.handle(new ReviewAnalysisEvent.Analyzed(UUID.randomUUID().toString(), r, oldHash, 0.01, true,
                0.99, true, List.of(), "test", null, false));
        assertEquals(1, summary().get("ratingCount").asInt()); // eski imzalı sonuç yok sayıldı
        decide(r, "MISMATCH", 409); // henüz incelenmedi
    }

    @Test
    void offensiveResultPullsPublishedReviewIntoReview() throws Exception {
        long clean = review(5, "Harika ürün, çok memnun kaldım.");
        long bad = review(1, "Mal mısınız, iki kere yanlış ürün gönderdiniz.");
        assertEquals(2, summary().get("ratingCount").asInt());

        handler.handle(offensive(clean, 0.02, false));
        handler.handle(offensive(bad, 0.97, true));

        assertEquals("PUBLISHED", status(clean));
        assertEquals("IN_REVIEW", status(bad));
        assertEquals("AI_OFFENSIVE", reasons(bad));
        assertEquals(0.97, jdbc.queryForObject("SELECT offensive_score FROM product_reviews WHERE id = ?", Double.class, bad));
        assertEquals(1, summary().get("ratingCount").asInt()); // yayından çıkan yorum sayılmaz
        assertEquals(1, list("").get("items").size());
        assertEquals("AI_OFFENSIVE", pendingItem(bad).get("filterReasons").get(0).asString());

        // Aynı sonuç yeniden gelirse sebep tekrar eklenmez.
        handler.handle(offensive(bad, 0.97, true));
        assertEquals("AI_OFFENSIVE", reasons(bad));
    }

    @Test
    void offProductReviewIsPulledButOldOnesAndGeneralTopicsStay() throws Exception {
        // Sahip kararı 2026-12-11: telefona yalnız "lezzet" konulu yorum admin kuyruğuna; ret yok.
        Long phoneCategory = jdbc.queryForObject("INSERT INTO categories (name) VALUES ('Telefon test') RETURNING id", Long.class);
        try {
            jdbc.update("INSERT INTO product_categories (product_id, category_id) VALUES (?, ?)", product, phoneCategory);
            jdbc.update("UPDATE review_topics SET product_types = 'gıda' WHERE code = ?", codes.get(0));
            jdbc.update("UPDATE review_topics SET product_types = 'telefon, elektronik' WHERE code = ?", codes.get(1));
            long author = data.user("Yazan", "Kişi");
            long orange = data.review(product, author, 5, "Şimdiye kadar yediğim en tatlı portakallar.", "PUBLISHED");
            long battery = review(4, "Bataryası iyi ama portakal gibi turuncu.");
            long general = review(4, "Tadı güzel, kargo da hızlıydı.");

            handler.handle(analyzed(orange, false, false, List.of(codes.get(0))));
            handler.handle(analyzed(battery, false, false, List.of(codes.get(0), codes.get(1))));
            handler.handle(analyzed(general, false, false, List.of(codes.get(0), codes.get(2)))); // genel konu var

            assertEquals("IN_REVIEW", status(orange));
            assertEquals("AI_OFF_PRODUCT", reasons(orange));
            assertEquals("AI_OFF_PRODUCT", pendingItem(orange).get("filterReasons").get(0).asString());
            assertEquals("PUBLISHED", status(battery));
            assertEquals("PUBLISHED", status(general));
            // Telefonda "gıda" konusu süzgeçte görünmez; elektronik ve genel konu görünür.
            JsonNode topicList = api.expect(api.get("/api/products/" + product + "/reviews/topics", null), 200);
            assertFalse(topicList.toString().contains(codes.get(0)), topicList.toString());
            assertTrue(topicList.toString().contains("Test konu " + codes.get(1)), topicList.toString());
            assertTrue(topicList.toString().contains("Test konu " + codes.get(2)), topicList.toString());

            // Yazan aynı metni yeniden kaydederse incelemede kalır.
            api.expect(api.put("/api/reviews/" + orange,
                    api.body(5, "Şimdiye kadar yediğim en tatlı portakallar.", "INITIALS"), author), 200);
            assertEquals("IN_REVIEW", status(orange));
            assertEquals("AI_OFF_PRODUCT", reasons(orange));

            // Admin yayımlarsa aynı sürüm yeniden çekilmez.
            jdbc.update("UPDATE product_reviews SET status = 'PUBLISHED', moderated_at = now() + interval '1 second' WHERE id = ?", orange);
            handler.handle(analyzed(orange, false, false, List.of(codes.get(0))));
            assertEquals("PUBLISHED", status(orange));

            // Önceden analiz edilmiş yorum, model değişince yapılan yeniden analizde çekilmez.
            long old = review(5, "Portakallar çok sulu.");
            jdbc.update("UPDATE product_reviews SET analysis_input = md5(rating || ':' || body) WHERE id = ?", old);
            handler.handle(analyzed(old, false, false, List.of(codes.get(0))));
            assertEquals("PUBLISHED", status(old));
        } finally {
            jdbc.update("DELETE FROM product_categories WHERE category_id = ?", phoneCategory);
            jdbc.update("DELETE FROM categories WHERE id = ?", phoneCategory);
        }
    }

    @Test
    void offProductReasonIsAddedToReviewAlreadyPulledAsOffensive() throws Exception {
        Long phoneCategory = jdbc.queryForObject("INSERT INTO categories (name) VALUES ('Telefon test') RETURNING id", Long.class);
        try {
            jdbc.update("INSERT INTO product_categories (product_id, category_id) VALUES (?, ?)", product, phoneCategory);
            jdbc.update("UPDATE review_topics SET product_types = 'gıda' WHERE code = ?", codes.get(0));
            long r = review(1, "Mal mısınız, portakallar çürük geldi.");
            handler.handle(new ReviewAnalysisEvent.Analyzed(UUID.randomUUID().toString(), r, hash(r),
                    0.5, false, 0.1, false, List.of(codes.get(0)), "test-v1", 0.97, true));
            assertEquals("IN_REVIEW", status(r));
            assertEquals("AI_OFFENSIVE,AI_OFF_PRODUCT", reasons(r));
        } finally {
            jdbc.update("DELETE FROM product_categories WHERE category_id = ?", phoneCategory);
            jdbc.update("DELETE FROM categories WHERE id = ?", phoneCategory);
        }
    }

    @Test
    void offProductNeedsKnownProductType() throws Exception {
        jdbc.update("UPDATE review_topics SET product_types = 'gıda' WHERE code = ?", codes.get(0));
        long r = review(5, "Şimdiye kadar yediğim en tatlı portakallar.");
        handler.handle(analyzed(r, false, false, List.of(codes.get(0))));
        assertEquals("PUBLISHED", status(r)); // test ürününün kategorisi yok: tür bilinmiyor
    }

    @Test
    void adminApprovedVersionIsNotPulledAgainButEditIsCheckedAgain() throws Exception {
        long r = review(5, "Ulan çok güzel ürün, sağ olun.");
        handler.handle(offensive(r, 0.9, true));
        assertEquals("IN_REVIEW", status(r));

        JsonNode item = pendingItem(r);
        api.expect(api.post("/api/admin/reviews/" + r + "/publish",
                "{\"expectedUpdatedAt\":\"" + item.get("updatedAt").asString() + "\"}", admin), 200);
        assertEquals("PUBLISHED", status(r));

        handler.handle(offensive(r, 0.9, true)); // model değişince aynı metin yeniden analiz edilir
        assertEquals("PUBLISHED", status(r)); // admin kararı korunur

        // Sahibi düzenler (ör. hakaret ekler): yeni sürüm yine denetlenir.
        jdbc.update("UPDATE product_reviews SET body = 'Satıcı tam bir mal.', updated_at = now() + interval '1 second' WHERE id = ?", r);
        handler.handle(offensive(r, 0.95, true));
        assertEquals("IN_REVIEW", status(r));
    }

    @Test
    void authorCannotRepublishPulledReviewBySavingSameText() throws Exception {
        long author = data.user("Yazan", "Kişi");
        long r = data.review(product, author, 2, "a.q bu ne biçim paketleme, ürün darmadağın.", "PUBLISHED");
        recompute();
        handler.handle(offensive(r, 0.9, true));
        assertEquals("IN_REVIEW", status(r));

        // Aynı puan ve metin (yalnız görünen isim değişti): kelime listesi temiz bulsa da incelemede kalır.
        api.expect(api.put("/api/reviews/" + r,
                api.body(2, "a.q bu ne biçim paketleme, ürün darmadağın.", "INITIALS"), author), 200);
        assertEquals("IN_REVIEW", status(r));
        assertEquals("AI_OFFENSIVE", reasons(r));
        assertEquals(0, summary().get("ratingCount").asInt());

        // Metin değişirse yeni sürüm yayına girer; imza değiştiği için yeniden analiz edilir.
        api.expect(api.put("/api/reviews/" + r,
                api.body(2, "Paketleme kötüydü, ürün darmadağın geldi.", "INITIALS"), author), 200);
        assertEquals("PUBLISHED", status(r));
        assertNull(reasons(r));
        assertTrue(!hash(r).equals(jdbc.queryForObject(
                "SELECT analysis_input FROM product_reviews WHERE id = ?", String.class, r))); // yeniden istenecek
    }

    @Test
    void pullClosesSummaryThatMayContainPulledText() {
        long r = review(1, "Satıcı tam bir mal, mesajlara cevap vermiyor.");
        jdbc.update("""
                INSERT INTO product_review_summaries (product_id, summary_text, based_on_review_count, model_version,
                                                      generated_at, source_content_version, request_id)
                SELECT product_id, 'Özet metni.', 1, 'test', now(), greatest(content_version, 1), gen_random_uuid()
                  FROM product_review_stats WHERE product_id = ?""", product);

        handler.handle(offensive(r, 0.95, true));

        assertEquals("IN_REVIEW", status(r));
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT suppressed FROM product_review_summaries WHERE product_id = ?", Boolean.class, product));
    }

    @Test
    void offensiveResultDoesNotTouchReviewsThatAreNotPublished() {
        long r = data.review(product, data.user("Yazan", "Kişi"), 2, "Siktir edin böyle satışı.", "IN_REVIEW");
        jdbc.update("UPDATE product_reviews SET filter_reasons = 'PROFANITY' WHERE id = ?", r);
        handler.handle(offensive(r, 0.99, true));
        assertEquals("IN_REVIEW", status(r));
        assertEquals("PROFANITY", reasons(r)); // kelime listesinin sebebi kalır, yapay zekâ eklemez
        long hidden = data.review(product, data.user("Yazan", "Kişi"), 2, "Gizli yorum metni burada.", "HIDDEN");
        handler.handle(offensive(hidden, 0.99, true));
        assertEquals("HIDDEN", status(hidden));
    }

    @Test
    void olderServiceWithoutOffensiveFieldsLeavesScoreEmpty() throws Exception {
        long r = review(4, "Güzel ürün, hızlı kargo.");
        handler.handle(analyzed(r, false, false, List.of()));
        assertEquals("PUBLISHED", status(r));
        assertNull(jdbc.queryForObject("SELECT offensive_score FROM product_reviews WHERE id = ?", Double.class, r));
    }

    @Test
    void threeStarUsesOnlyMismatchModel() throws Exception {
        long r = review(3, "Mükemmel, kusursuz, harika.");
        handler.handle(new ReviewAnalysisEvent.Analyzed(UUID.randomUUID().toString(), r, hash(r), null, false,
                0.9, true, List.of(), "test", null, false));
        assertEquals("QUEUE", state(r));
        assertEquals(1, summary().get("ratingCount").asInt());
    }

    @Test
    void topicsFilterCloseMergeAndAdminFix() throws Exception {
        long a = review(4, "Kargo hızlıydı, kalite iyi.");
        long b = review(2, "Kargo geç geldi.");
        handler.handle(analyzed(a, false, false, List.of(codes.get(0), codes.get(1))));
        handler.handle(analyzed(b, false, false, List.of(codes.get(0))));

        JsonNode t = api.expect(api.get("/api/products/" + product + "/reviews/topics", null), 200);
        assertEquals(2, t.size());
        assertEquals(topics.get(0).longValue(), t.get(0).get("id").asLong());
        assertEquals(2, t.get(0).get("count").asInt());
        assertEquals(1, list("&topic=" + topics.get(1)).get("items").size());
        assertEquals(2, list("&topic=" + topics.get(0)).get("items").size());

        // Kapatılan konu mağazadan kalkar.
        api.expect(api.post("/api/admin/review-ai/topics/" + topics.get(1) + "/close", "{}", admin), 200);
        assertEquals(1, api.expect(api.get("/api/products/" + product + "/reviews/topics", null), 200).size());
        assertEquals(0, list("&topic=" + topics.get(1)).get("items").size());

        // Birleştirme: konu 0'ın yorumları (ve soruları) konu 2'ye geçer; model eski kodu artık konu 2'ye yazar.
        Long question = jdbc.queryForObject("""
                INSERT INTO product_questions (product_id, asker_name, question, status, answer, answered_at)
                VALUES (?, 'Misafir', 'Kargo kaç günde gelir?', 'PUBLISHED', 'İki günde.', now()) RETURNING id""",
                Long.class, product);
        jdbc.update("INSERT INTO product_question_topics (question_id, topic_id) VALUES (?, ?)", question, topics.get(0));
        api.expect(api.post("/api/admin/review-ai/topics/" + topics.get(0) + "/merge",
                "{\"targetId\":" + topics.get(2) + "}", admin), 200);
        assertEquals(2, list("&topic=" + topics.get(2)).get("items").size());
        JsonNode q = api.expect(api.get("/api/products/" + product + "/questions?topic=" + topics.get(2), null), 200);
        assertEquals(1, q.get("items").size());
        assertEquals(topics.get(2).longValue(),
                api.expect(api.get("/api/products/" + product + "/questions/topics", null), 200).get(0).get("id").asLong());
        long c = review(5, "Kargo çok hızlıydı.");
        handler.handle(analyzed(c, false, false, List.of(codes.get(0))));
        assertEquals(3, list("&topic=" + topics.get(2)).get("items").size());

        // Admin düzeltmesi: yeni model sonucu aynı metin için ezmez; eğitim verisi yazılır.
        String body = "{\"topicIds\":[],\"inputHash\":\"" + hash(c) + "\"}";
        api.expect(api.put("/api/admin/review-ai/reviews/" + c + "/topics", body, admin), 200);
        handler.handle(analyzed(c, false, false, List.of(codes.get(2))));
        assertEquals(2, list("&topic=" + topics.get(2)).get("items").size());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_ai_feedback WHERE review_id = ? AND kind = 'TOPICS'",
                Integer.class, c));
        // Müşteri konu atayamaz: admin ucu müşteriye kapalı.
        long customer = data.user("Müşteri", "Kişi");
        assertEquals(403, api.put("/api/admin/review-ai/reviews/" + c + "/topics", body, customer).status());
    }

    @Test
    void proposedTopicNeedsApproval() throws Exception {
        long a = review(4, "Su geçirmiyor, yağmurda kuru kaldı.");
        long b = review(5, "Su geçirmez, çok iyi.");
        String name = "Su geçirmezlik " + UUID.randomUUID().toString().substring(0, 4);
        handler.handle(new ReviewAnalysisEvent.TopicsProposed(UUID.randomUUID().toString(), List.of(
                new ReviewAnalysisEvent.Proposal(name, List.of("su", "yağmur"), List.of("ayakkabı"), List.of(a, b, 999_999_999L)))));
        long id = jdbc.queryForObject("SELECT id FROM review_topics WHERE name = ?", Long.class, name);
        assertEquals("PROPOSED", jdbc.queryForObject("SELECT status FROM review_topics WHERE id = ?", String.class, id));
        assertEquals(0, api.expect(api.get("/api/products/" + product + "/reviews/topics", null), 200).size());

        // Aynı ad yeniden önerilirse ikinci kayıt açılmaz.
        handler.handle(new ReviewAnalysisEvent.TopicsProposed(UUID.randomUUID().toString(), List.of(
                new ReviewAnalysisEvent.Proposal(name.toUpperCase(), List.of(), List.of(), List.of(a)))));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_topics WHERE lower(name) = lower(?)", Integer.class, name));

        api.expect(api.post("/api/admin/review-ai/topics/" + id + "/approve", "{}", admin), 200);
        JsonNode t = api.expect(api.get("/api/products/" + product + "/reviews/topics", null), 200);
        assertEquals(1, t.size());
        assertEquals(2, t.get(0).get("count").asInt());
        api.expect(api.post("/api/admin/review-ai/topics/" + id + "/rename", "{\"name\":\"Su Geçirmezlik\"}", admin), 200);
        assertEquals("Su Geçirmezlik", api.expect(api.get("/api/products/" + product + "/reviews/topics", null), 200)
                .get(0).get("name").asString());
    }

    @Test
    void parserRejectsMismatchedRoutingKeyAndBadHash() {
        String body = """
                {"messageId":"%s","type":"ReviewAnalyzed","version":1,"occurredAt":"2026-12-05T10:00:00Z",
                 "data":{"reviewId":5,"inputHash":"%s","sentimentPositive":0.2,"sentimentMismatch":true,
                         "mismatchScore":0.8,"modelMismatch":true,"topics":["KRG"],"modelVersion":"v1"}}""";
        String id = UUID.randomUUID().toString();
        byte[] ok = body.formatted(id, "0123456789abcdef0123456789abcdef").getBytes(StandardCharsets.UTF_8);
        assertTrue(ReviewAnalysisEvents.parse(json, ok, "review.analysis.completed", null, null)
                instanceof ReviewAnalysisEvent.Analyzed);
        assertTrue(ReviewAnalysisEvents.isAnalysisMessage(json, ok, ReviewAiTopology.EVENTS_QUEUE));
        assertThrows(ReviewAiEventException.class,
                () -> ReviewAnalysisEvents.parse(json, ok, "review.summary.generated", null, null));
        byte[] bad = body.formatted(id, "nothex").getBytes(StandardCharsets.UTF_8);
        assertThrows(ReviewAiEventException.class,
                () -> ReviewAnalysisEvents.parse(json, bad, "review.analysis.completed", null, null));
    }

    @Test
    void requesterMarksSentReviewsAndRetriesAfterBrokerFailure() {
        long r = review(4, "İstek gidecek yorum metni.");
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("broker kapalı")));
        new ReviewAnalysisRequester(named, broken, json, Duration.ofHours(6)).requestDue();
        assertEquals(null, jdbc.queryForObject("SELECT analysis_requested_input FROM product_reviews WHERE id = ?", String.class, r));

        RabbitTemplate ok = mock(RabbitTemplate.class);
        ReviewAnalysisRequester requester = new ReviewAnalysisRequester(named, ok, json, Duration.ofHours(6));
        assertTrue(requester.requestDue() >= 1);
        assertEquals(hash(r), jdbc.queryForObject("SELECT analysis_requested_input FROM product_reviews WHERE id = ?", String.class, r));
        int before = mockingCalls(ok);
        requester.requestDue(); // aynı imza yeniden istenmez
        verify(ok, times(before)).invoke(any());
    }

    @Test
    void rerunFlagSendsUnchangedReviewOnceAndKeepsAdminDecisions() throws Exception {
        long decided = review(5, "Berbat, ilk gün bozuldu.");
        long fixed = review(4, "Kargo hızlıydı.");
        RabbitTemplate ok = mock(RabbitTemplate.class);
        ReviewAnalysisRequester requester = new ReviewAnalysisRequester(named, ok, json, Duration.ofHours(6));
        requestUntilSent(requester, decided, fixed);
        handler.handle(analyzed(decided, true, true, List.of()));
        handler.handle(analyzed(fixed, false, false, List.of(codes.get(0))));
        decide(decided, "MISMATCH", 200);
        String body = "{\"topicIds\":[" + topics.get(1) + "],\"inputHash\":\"" + hash(fixed) + "\"}";
        api.expect(api.put("/api/admin/review-ai/reviews/" + fixed + "/topics", body, admin), 200);
        String decidedSent = requestedAt(decided);
        String fixedSent = requestedAt(fixed);
        requester.requestDue(); // metin aynı, işaret yok: yeniden gitmez
        assertEquals(decidedSent, requestedAt(decided));
        assertEquals(fixedSent, requestedAt(fixed));

        // Yeni model: migration işareti koyar (V33 ile aynı).
        jdbc.update("UPDATE product_reviews SET analysis_rerun_since = now() WHERE id IN (?, ?)", decided, fixed);
        requestUntilSent(requester, decided, fixed); // metin aynı olsa da ikisi de yeniden gider
        decidedSent = requestedAt(decided);
        fixedSent = requestedAt(fixed);
        requester.requestDue(); // yanıt beklenirken yeniden gitmez
        assertEquals(decidedSent, requestedAt(decided));
        assertEquals(fixedSent, requestedAt(fixed));

        // Eski sürüm servis yanıt verirse işaret kalkmaz ama istek hemen yinelenmez (yalnız zaman aşımıyla).
        handler.handle(analyzed(decided, false, false, List.of(), "eski-model"));
        assertTrue(rerunPending(decided));
        requester.requestDue();
        assertEquals(decidedSent, requestedAt(decided));

        // Beklenen model sonucu: admin kararları korunur, işaret kalkar.
        handler.handle(analyzed(decided, false, false, List.of(codes.get(2)), EXPECTED_MODEL));
        handler.handle(analyzed(fixed, true, false, List.of(codes.get(2)), EXPECTED_MODEL));
        assertEquals("ADMIN_MISMATCH", state(decided));
        assertEquals("QUEUE", state(fixed));
        assertEquals(List.of(topics.get(1)), jdbc.queryForList(
                "SELECT topic_id FROM product_review_topics WHERE review_id = ? ORDER BY topic_id", Long.class, fixed));
        assertFalse(rerunPending(decided));
        assertFalse(rerunPending(fixed));
        requester.requestDue(); // bir kez: işaret kalktı, metin aynı
        assertEquals(decidedSent, requestedAt(decided));
        assertEquals(fixedSent, requestedAt(fixed));
    }

    @Test
    void v34MergesSevenWeakSeedTopicsAndOldCodesLandOnTarget() throws Exception {
        java.util.Map<String, String> into = java.util.Map.of("UYM", "KAL", "AKS", "KAL", "ETK", "KAL", "PRF", "KAL",
                "EGL", "COC", "SAG", "COC", "HED", "PKT");
        for (var m : into.entrySet()) {
            assertEquals("CLOSED", jdbc.queryForObject("SELECT status FROM review_topics WHERE code = ?", String.class,
                    m.getKey()), m.getKey());
            assertEquals(jdbc.queryForObject("SELECT id FROM review_topics WHERE code = ?", Long.class, m.getValue()),
                    jdbc.queryForObject("SELECT merged_into FROM review_topics WHERE code = ?", Long.class, m.getKey()));
        }
        assertEquals(43, jdbc.queryForObject(
                "SELECT count(*) FROM review_topics WHERE origin = 'SEED' AND status = 'ACTIVE' AND code NOT LIKE 'T-%'",
                Integer.class));
        // Model eski kodu üretse de yorum hedef konuya bağlanır.
        long r = review(4, "Telefonuma uymadı ama kalitesi iyi.");
        handler.handle(analyzed(r, false, false, List.of("UYM")));
        assertEquals(List.of("KAL"), jdbc.queryForList("""
                SELECT t.code FROM product_review_topics pt JOIN review_topics t ON t.id = pt.topic_id
                 WHERE pt.review_id = ?""", String.class, r));
    }

    // ---- yardımcılar

    private void requestUntilSent(ReviewAnalysisRequester requester, long... ids) {
        java.util.Map<Long, String> before = new java.util.HashMap<>();
        for (long id : ids) {
            before.put(id, String.valueOf(requestedAt(id)));
        }
        for (int i = 0; i < 20; i++) {
            requester.requestDue();
            boolean all = true;
            for (long id : ids) {
                all &= !before.get(id).equals(String.valueOf(requestedAt(id)));
            }
            if (all) {
                return;
            }
        }
        throw new AssertionError("istek gönderilmedi");
    }

    private String requestedAt(long reviewId) {
        return jdbc.queryForObject("SELECT analysis_requested_at::text FROM product_reviews WHERE id = ?",
                String.class, reviewId);
    }

    private static int mockingCalls(RabbitTemplate template) {
        return (int) org.mockito.Mockito.mockingDetails(template).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("invoke")).count();
    }

    private long review(int rating, String body) {
        long id = data.review(product, data.user("Yazan", "Kişi"), rating, body, "PUBLISHED");
        recompute();
        return id;
    }

    private void recompute() {
        jdbc.execute("SELECT 1"); // aynı bağlantı değil; sayılar SQL ile hesaplanır
        named.getJdbcTemplate().update("INSERT INTO product_review_stats (product_id) VALUES (?) ON CONFLICT DO NOTHING", product);
        handlerRecompute();
    }

    @Autowired private com.sarikaya.e_ticaret.review.service.ReviewStatsService stats;
    @Autowired private org.springframework.transaction.PlatformTransactionManager tx;

    private void handlerRecompute() {
        new org.springframework.transaction.support.TransactionTemplate(tx).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
    }

    private String hash(long reviewId) {
        return jdbc.queryForObject("SELECT md5(rating || ':' || body) FROM product_reviews WHERE id = ?", String.class, reviewId);
    }

    private String state(long reviewId) {
        return jdbc.queryForObject("SELECT mismatch_state FROM product_reviews WHERE id = ?", String.class, reviewId);
    }

    private ReviewAnalysisEvent.Analyzed analyzed(long reviewId, boolean sentimentMismatch, boolean modelMismatch,
                                                  List<String> topicCodes) {
        return analyzed(reviewId, sentimentMismatch, modelMismatch, topicCodes, "test-v1");
    }

    private ReviewAnalysisEvent.Analyzed analyzed(long reviewId, boolean sentimentMismatch, boolean modelMismatch,
                                                  List<String> topicCodes, String model) {
        return new ReviewAnalysisEvent.Analyzed(UUID.randomUUID().toString(), reviewId, hash(reviewId),
                sentimentMismatch ? 0.95 : 0.05, sentimentMismatch, modelMismatch ? 0.9 : 0.1, modelMismatch,
                topicCodes, model, null, false);
    }

    /** Yalnız kötü içerik kararı olan analiz (çelişki yok, konu yok). */
    private ReviewAnalysisEvent.Analyzed offensive(long reviewId, double score, boolean offensive) {
        return new ReviewAnalysisEvent.Analyzed(UUID.randomUUID().toString(), reviewId, hash(reviewId),
                0.5, false, 0.1, false, List.of(), "test-v1", score, offensive);
    }

    /** Admin listesinde (incelemede bekleyenler) bu yorumun satırı. */
    private JsonNode pendingItem(long reviewId) throws Exception {
        for (JsonNode item : api.expect(api.get("/api/admin/reviews?status=IN_REVIEW&productId=" + product, admin), 200).get("items")) {
            if (item.get("id").asLong() == reviewId) {
                return item;
            }
        }
        throw new AssertionError("incelemede bekleyenlerde yok: " + reviewId);
    }

    private String status(long reviewId) {
        return jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, reviewId);
    }

    private String reasons(long reviewId) {
        return jdbc.queryForObject("SELECT filter_reasons FROM product_reviews WHERE id = ?", String.class, reviewId);
    }

    private boolean rerunPending(long reviewId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT analysis_rerun_since IS NOT NULL FROM product_reviews WHERE id = ?", Boolean.class, reviewId));
    }

    private void decide(long reviewId, String decision, int status) throws Exception {
        String body = "{\"decision\":\"" + decision + "\",\"inputHash\":\"" + hash(reviewId) + "\"}";
        assertEquals(status, api.post("/api/admin/review-ai/mismatches/" + reviewId, body, admin).status());
    }

    private JsonNode mismatches(String state) throws Exception {
        return api.expect(api.get("/api/admin/review-ai/mismatches?state=" + state, admin), 200);
    }

    private JsonNode summary() throws Exception {
        return api.expect(api.get("/api/products/" + product + "/reviews/summary", null), 200);
    }

    private JsonNode list(String query) throws Exception {
        return api.expect(api.get("/api/products/" + product + "/reviews?size=50" + query, null), 200);
    }
}
