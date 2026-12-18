package com.sarikaya.e_ticaret.question;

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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Set;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Soru-cevap: misafir/üye soru sorar, admin cevaplayınca yayınlanır; reddetme, yetki, sınırlar, audit. */
@IntegrationTest
@AutoConfigureMockMvc
class ProductQuestionApiTest {
    private static final String Q = "Bu ürün kaç gramdır, paketi büyük mü?";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private ProductQuestionRateLimiter limiter;
    @Autowired private PlatformTransactionManager txManager;
    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;
    private long member;
    private long admin;

    @BeforeEach
    void setUp() {
        limiter.clear();
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
        member = data.user("Berke", "Güz");
        admin = data.user("Ada", "Yönetici", "ADMIN");
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM product_questions WHERE product_id = ?", product);
        data.cleanup();
    }

    private Response ask(long productId, String text, Long userId) throws Exception {
        return api.post("/api/products/" + productId + "/questions", body("question", text), userId);
    }

    private static String body(String field, String text) {
        return "{\"" + field + "\":" + (text == null ? "null" : "\"" + text.replace("\"", "\\\"") + "\"") + "}";
    }

    private int version(long id) {
        return jdbc.queryForObject("SELECT version FROM product_questions WHERE id = ?", Integer.class, id);
    }

    private static String answerBody(String text, Integer version) {
        return "{\"answer\":" + (text == null ? "null" : "\"" + text + "\"") + ",\"version\":" + version + "}";
    }

    private Response answer(long id, String text, Long userId) throws Exception {
        Integer v = jdbc.queryForObject("SELECT max(version) FROM product_questions WHERE id = ?", Integer.class, id);
        return api.put("/api/admin/questions/" + id + "/answer", answerBody(text, v == null ? 0 : v), userId);
    }

    private Response reject(long id, Long userId) throws Exception {
        return api.put("/api/admin/questions/" + id + "/reject", "{\"version\":" + version(id) + "}", userId);
    }

    private JsonNode publicList(Long userId) throws Exception {
        return api.expect(api.get("/api/products/" + product + "/questions", userId), 200);
    }

    @Test
    void questionsSkipTheWordFilterAndStayAnswerable() throws Exception {
        for (String text : new String[]{"Bu amk ürün kaç gram geliyor?", "Detaylar www.ornek-site.com adresinde mi?"}) {
            assertEquals("PENDING", api.expect(ask(product, text, null), 201).get("status").asString());
        }
        JsonNode pending = api.expect(api.get("/api/admin/questions?status=PENDING", admin), 200);
        assertEquals(2, pending.get("total").asLong());
        assertEquals(0, pending.get("items").get(0).get("filterReasons").size());
        assertEquals(0, pending.get("items").get(1).get("filterReasons").size());
        api.expect(answer(pending.get("items").get(0).get("id").asLong(), "500 gram.", admin), 200);
        assertEquals(1, publicList(null).get("total").asLong());
    }

    @Test
    void offensiveVerdictIsStoredWithoutChangingTheQuestion() throws Exception {
        long id = api.expect(ask(product, Q, null), 201).get("id").asLong();
        String path = "/api/admin/questions/" + id + "/offensive-verdict";
        assertEquals(403, api.put(path, "{\"offensive\":true}", member).status());
        assertEquals(403, api.put(path, "{\"offensive\":true}", null).status());
        assertEquals(400, api.put(path, "{}", admin).status());
        assertEquals(404, api.put("/api/admin/questions/999999999/offensive-verdict", "{\"offensive\":true}", admin).status());
        assertNull(jdbc.queryForObject("SELECT offensive_verdict FROM product_questions WHERE id = ?", Boolean.class, id));

        int before = version(id);
        JsonNode marked = api.expect(api.put(path, "{\"offensive\":true}", admin), 200);
        assertTrue(marked.get("offensiveVerdict").asBoolean());
        assertEquals("PENDING", marked.get("status").asString());
        assertEquals(before, version(id)); // yazılmakta olan cevap 409 almaz

        // Karar değiştirilebilir; küfür denmiş soru yine cevaplanır ve karar durur.
        JsonNode changed = api.expect(api.put(path, "{\"offensive\":false}", admin), 200);
        assertEquals(false, changed.get("offensiveVerdict").asBoolean());
        api.expect(api.put(path, "{\"offensive\":true}", admin), 200);
        api.expect(answer(id, "500 gram.", admin), 200);
        assertEquals(true, jdbc.queryForObject("SELECT offensive_verdict FROM product_questions WHERE id = ?", Boolean.class, id));
        // Her değişiklik denetim kaydında; soru metni yok.
        List<String> audits = jdbc.queryForList("SELECT to_jsonb(a)::text FROM admin_audit_log a WHERE target_type = 'PRODUCT_QUESTION'"
                + " AND target_id = ? AND action = 'QUESTION_OFFENSIVE_VERDICT'", String.class, String.valueOf(id));
        assertEquals(3, audits.size());
        assertTrue(audits.stream().noneMatch(x -> x.contains(Q)));
        // Karar mağazada görünmez.
        assertNull(publicList(null).get("items").get(0).get("offensiveVerdict"));
    }

    @Test
    void guestQuestionIsHiddenUntilAdminAnswers() throws Exception {
        JsonNode asked = api.expect(ask(product, Q, null), 201);
        assertEquals("PENDING", asked.get("status").asString());
        long id = asked.get("id").asLong();
        assertEquals(0, publicList(null).get("total").asLong());

        assertEquals(1, api.expect(api.get("/api/admin/questions/pending-count", admin), 200).get("count").asLong());
        JsonNode pending = api.expect(api.get("/api/admin/questions?status=PENDING", admin), 200);
        assertEquals(1, pending.get("total").asLong());
        JsonNode row = pending.get("items").get(0);
        assertEquals("Misafir", row.get("askerName").asString());
        assertTrue(row.get("userId").isNull());

        JsonNode answered = api.expect(answer(id, "Paket 500 gramdır.", admin), 200);
        assertEquals("PUBLISHED", answered.get("status").asString());

        JsonNode list = publicList(null);
        assertEquals(1, list.get("total").asLong());
        JsonNode item = list.get("items").get(0);
        assertEquals(Q, item.get("question").asString());
        assertEquals("Paket 500 gramdır.", item.get("answer").asString());
        assertEquals("Misafir", item.get("askerName").asString());
        // Mağaza yanıtında soranın kimliği yok.
        Set<String> fields = new HashSet<>();
        item.propertyNames().forEach(fields::add);
        assertEquals(Set.of("id", "question", "askerName", "askedAt", "answer", "answeredAt"), fields);

        Integer audits = jdbc.queryForObject("""
                SELECT count(*) FROM admin_audit_log WHERE target_type = 'PRODUCT_QUESTION' AND target_id = ?
                   AND action = 'QUESTION_ANSWER' AND details::text NOT LIKE '%gram%'""", Integer.class,
                String.valueOf(id));
        assertEquals(1, audits);
    }

    @Test
    void memberSeesOwnPendingQuestionWithMaskedName() throws Exception {
        long id = api.expect(ask(product, Q, member), 201).get("id").asLong();
        JsonNode list = publicList(member);
        assertEquals(0, list.get("total").asLong());
        assertEquals(1, list.get("mine").size());
        assertEquals("PENDING", list.get("mine").get(0).get("status").asString());
        assertEquals(0, publicList(null).get("mine").size());

        api.expect(answer(id, "Evet.", admin), 200);
        JsonNode after = publicList(member);
        assertEquals(0, after.get("mine").size());
        assertEquals("B**** G**", after.get("items").get(0).get("askerName").asString());
    }

    @Test
    void rejectHidesAndCanUnpublish() throws Exception {
        long id = api.expect(ask(product, Q, null), 201).get("id").asLong();
        api.expect(answer(id, "Evet, büyük.", admin), 200);
        assertEquals(1, publicList(null).get("total").asLong());
        JsonNode rejected = api.expect(reject(id, admin), 200);
        assertEquals("REJECTED", rejected.get("status").asString());
        assertEquals(0, publicList(null).get("total").asLong());
        // Tekrar cevaplanırsa yeniden yayınlanır.
        api.expect(answer(id, "Düzeltildi.", admin), 200);
        assertEquals("Düzeltildi.", publicList(null).get("items").get(0).get("answer").asString());
    }

    @Test
    void validationAndAccess() throws Exception {
        assertEquals(400, ask(product, "kısa", null).status());
        assertEquals(400, ask(product, null, null).status());
        assertEquals(400, ask(product, "x".repeat(501), null).status());
        assertEquals(201, ask(product, "  " + "a".repeat(500) + "  ", null).status());

        assertEquals(404, ask(data.product(false, false), Q, null).status());
        assertEquals(404, ask(data.product(true, true), Q, member).status());
        assertEquals(404, api.get("/api/products/999999999/questions", null).status());

        assertEquals(403, api.get("/api/admin/questions", member).status());
        assertFalse(api.get("/api/admin/questions", null).status() == 200);
        long id = api.expect(ask(product, Q, member), 201).get("id").asLong();
        assertEquals(403, answer(id, "Evet.", member).status());
        assertEquals(400, answer(id, " ", admin).status());
        assertEquals(404, answer(999999999L, "Evet.", admin).status());
        assertEquals(400, api.get("/api/admin/questions?status=FOO", admin).status());
    }

    @Test
    void rateLimitPerGuestIpAndPerMember() throws Exception {
        for (int i = 0; i < ProductQuestionRateLimiter.LIMIT; i++) {
            assertEquals(201, ask(product, Q, null).status());
        }
        Response limited = ask(product, Q, null);
        assertEquals(429, limited.status());
        assertEquals("RATE_LIMITED", limited.code());
        // Üye kendi sayacıyla devam eder; geçersiz soru sayılmaz.
        assertEquals(400, ask(product, "kısa", member).status());
        for (int i = 0; i < ProductQuestionRateLimiter.LIMIT; i++) {
            assertEquals(201, ask(product, Q, member).status());
        }
        assertEquals(429, ask(product, Q, member).status());
    }

    // ---- Müdür bulguları ----

    @Test
    void staleAdminScreenGets409AndDoesNotOverwrite() throws Exception {
        long id = api.expect(ask(product, Q, null), 201).get("id").asLong();
        int seen = version(id); // iki admin aynı ekranı açtı
        api.expect(api.put("/api/admin/questions/" + id + "/answer", answerBody("A'nın cevabı.", seen), admin), 200);
        Response late = api.put("/api/admin/questions/" + id + "/answer", answerBody("B'nin cevabı.", seen), admin);
        assertEquals(409, late.status());
        assertEquals("QUESTION_CHANGED", late.code());
        assertEquals("A'nın cevabı.", publicList(null).get("items").get(0).get("answer").asString());

        // A yayından kaldırır; B eski ekrandan "Cevabı güncelle" der: geri yayınlanmaz.
        int published = version(id);
        api.expect(api.put("/api/admin/questions/" + id + "/reject", "{\"version\":" + published + "}", admin), 200);
        assertEquals(409, api.put("/api/admin/questions/" + id + "/answer", answerBody("Eski ekran.", published), admin).status());
        assertEquals(0, publicList(null).get("total").asLong());

        // Sürüm yoksa 400.
        assertEquals(400, api.put("/api/admin/questions/" + id + "/answer", "{\"answer\":\"Evet.\"}", admin).status());
        assertEquals(400, api.put("/api/admin/questions/" + id + "/reject", null, admin).status());
    }

    @Test
    void userWithQuestionsOrAnswersCannotBeDeleted() throws Exception {
        long id = api.expect(ask(product, Q, member), 201).get("id").asLong();
        long otherAdmin = data.user("Can", "Yönetici", "ADMIN");
        Response blocked = api.delete("/api/admin/users/" + member, otherAdmin);
        assertEquals(400, blocked.status(), blocked.raw());
        api.expect(answer(id, "Evet.", admin), 200);
        assertEquals(400, api.delete("/api/admin/users/" + admin, otherAdmin).status());
        // Sorusu olmayan kullanıcı silinebilir (mevcut akış bozulmadı).
        long plain = data.user("Deniz", "Boş");
        assertEquals(204, api.delete("/api/admin/users/" + plain, otherAdmin).status());
    }

    @Test
    void userDeleteWaitsForConcurrentQuestionAndReturns400() throws Exception {
        long otherAdmin = data.user("Can", "Yönetici", "ADMIN");
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        // Üye soru gönderiyor: satır eklendi ama işlem henüz bitmedi.
        CompletableFuture<Void> asking = CompletableFuture.runAsync(() -> new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            jdbc.update("INSERT INTO product_questions (product_id, user_id, asker_name, question) VALUES (?, ?, 'X.', ?)",
                    product, member, Q);
            inserted.countDown();
            try {
                assertTrue(commit.await(30, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(inserted.await(30, TimeUnit.SECONDS));
        CompletableFuture<Response> deleting = CompletableFuture.supplyAsync(() -> {
            try {
                return api.delete("/api/admin/users/" + member, otherAdmin);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(500);
        assertFalse(deleting.isDone(), "silme, süren soru işlemini beklemeli");
        commit.countDown();
        asking.get(30, TimeUnit.SECONDS);
        Response r = deleting.get(30, TimeUnit.SECONDS);
        assertEquals(400, r.status(), r.raw());
        assertTrue(users.existsById(member));
    }

    @Test
    void controlCharactersAre400NotServerError() throws Exception {
        Response r = ask(product, "Soru içinde \\u0000 NUL karakteri var", null);
        assertEquals(400, r.status(), r.raw());
        assertEquals("INVALID_TEXT", r.code());
        long id = api.expect(ask(product, Q, null), 201).get("id").asLong();
        Response a = answer(id, "Cevap \\u0000 bozuk", admin);
        assertEquals(400, a.status(), a.raw());
        // NBSP ile çevrili soru kırpılır; 10 karakterlik çekirdek geçerli.
        assertEquals(201, ask(product, "\u00A0\u00A0Kaç gram?!\u00A0", null).status());
    }

    @Test
    void notFoundProductDoesNotUseRateLimit() throws Exception {
        long hidden = data.product(false, false);
        for (int i = 0; i < ProductQuestionRateLimiter.LIMIT + 2; i++) {
            assertEquals(404, ask(hidden, Q, null).status());
        }
        assertEquals(201, ask(product, Q, null).status());
    }
}
