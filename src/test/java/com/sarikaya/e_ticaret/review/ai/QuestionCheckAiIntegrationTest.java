package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Soru denetimi isteği ve yanıtı: istek bir kez gider, puan yazılır, kötüyse etiket eklenir, karar adminde kalır;
 * konular yazılır ve müşteri soruları konuya göre süzebilir.
 */
@IntegrationTest
class QuestionCheckAiIntegrationTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate named;
    @Autowired private QuestionCheckHandler handler;
    @Autowired private com.sarikaya.e_ticaret.question.ProductQuestionService questions;
    private static final String MODEL = "kufur-v2+konu-v9";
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
        jdbc.update("DELETE FROM product_questions WHERE product_id = ?", product);
        data.cleanup();
    }

    private long question(String status, String reasons) {
        return jdbc.queryForObject("""
                INSERT INTO product_questions (product_id, asker_name, question, status, answer, filter_reasons)
                VALUES (?, 'Misafir', 'Bu ürün kaç gram geliyor acaba?', ?, ?, ?) RETURNING id""", Long.class,
                product, status, "PUBLISHED".equals(status) ? "500 gram." : null, reasons);
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("""
                SELECT status, filter_reasons, offensive_score, ai_checked_at, ai_requested_at
                  FROM product_questions WHERE id = ?""", id);
    }

    private void requestUntilSent(QuestionCheckRequester requester, long id) {
        for (int i = 0; i < 200 && row(id).get("ai_requested_at") == null; i++) {
            requester.requestDue();
        }
        assertNotNull(row(id).get("ai_requested_at"));
    }

    private QuestionCheckEvents.Checked checked(long id, double score, boolean offensive) {
        return checked(id, score, offensive, List.of(), MODEL);
    }

    private QuestionCheckEvents.Checked checked(long id, double score, boolean offensive, List<String> topics,
                                                String model) {
        return new QuestionCheckEvents.Checked(UUID.randomUUID().toString(), id, score, offensive, topics, model);
    }

    private QuestionCheckRequester requester(RabbitTemplate rabbit) {
        return new QuestionCheckRequester(named, rabbit, json, Duration.ofHours(6), MODEL);
    }

    private List<String> topicCodes(long id) {
        return jdbc.queryForList("""
                SELECT t.code FROM product_question_topics qt JOIN review_topics t ON t.id = qt.topic_id
                 WHERE qt.question_id = ? ORDER BY t.code""", String.class, id);
    }

    /** Ürün türünden bağımsız (her ürüne uyan) iki açık konu kodu. */
    private List<String> generalCodes() {
        return jdbc.queryForList("""
                SELECT code FROM review_topics WHERE status = 'ACTIVE' AND origin = 'SEED' AND product_types IS NULL
                 ORDER BY code LIMIT 2""", String.class);
    }

    @Test
    void pendingAndPublishedQuestionsAreAskedOnceAndNotWhenBrokerFails() {
        long pending = question("PENDING", null);
        long rejected = question("REJECTED", "PROFANITY_SEVERE");
        long published = question("PUBLISHED", null);
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("broker kapalı")));
        requester(broken).requestDue();
        assertNull(row(pending).get("ai_requested_at"));

        QuestionCheckRequester requester = requester(mock(RabbitTemplate.class));
        requestUntilSent(requester, pending);
        requestUntilSent(requester, published); // cevaplanmış soru da konuları için sorulur
        Object sentAt = row(pending).get("ai_requested_at");
        for (int i = 0; i < 50; i++) {
            requester.requestDue();
        }
        assertEquals(sentAt, row(pending).get("ai_requested_at")); // yanıt beklenirken yinelenmez
        assertNull(row(rejected).get("ai_requested_at"));

        // Beklenen modelden yanıt geldi: bir daha sorulmaz.
        handler.handle(checked(pending, 0.01, false));
        handler.handle(checked(published, 0.01, false));
        jdbc.update("UPDATE product_questions SET ai_requested_at = NULL WHERE id IN (?, ?)", pending, published);
        for (int i = 0; i < 50; i++) {
            requester.requestDue();
        }
        assertNull(row(pending).get("ai_requested_at"));
        assertNull(row(published).get("ai_requested_at"));
    }

    @Test
    void offensiveQuestionGetsLabelButStaysPendingAndCleanOneOnlyGetsScore() {
        long bad = question("PENDING", "LINK");
        handler.handle(checked(bad, 0.993, true));
        Map<String, Object> r = row(bad);
        assertEquals("PENDING", r.get("status")); // karar adminde
        assertEquals("AI_OFFENSIVE,LINK", r.get("filter_reasons"));
        assertEquals(0.993f, (Float) r.get("offensive_score"), 1e-6);
        assertNotNull(r.get("ai_checked_at"));

        // Aynı yanıt ikinci kez gelirse hiçbir şey değişmez.
        handler.handle(checked(bad, 0.2, false));
        assertEquals(0.993f, (Float) row(bad).get("offensive_score"), 1e-6);

        long clean = question("PENDING", null);
        handler.handle(checked(clean, 0.004, false));
        assertNull(row(clean).get("filter_reasons"));
        assertEquals(0.004f, (Float) row(clean).get("offensive_score"), 1e-6);

        handler.handle(checked(999_999_999L, 0.9, true)); // soru yok: yok sayılır
    }

    @Test
    void answerArrivingAfterAdminDecisionAddsNoLabel() {
        long answered = question("PUBLISHED", null);
        handler.handle(checked(answered, 0.95, true));
        assertEquals("PUBLISHED", row(answered).get("status"));
        assertNull(row(answered).get("filter_reasons"));
    }

    @Test
    void topicsAreWrittenReplacedAndFilterable() {
        List<String> codes = generalCodes();
        assertEquals(2, codes.size());
        long q1 = question("PUBLISHED", null);
        long q2 = question("PUBLISHED", null);
        long rejected = question("REJECTED", null);
        handler.handle(checked(q1, 0.01, false, List.of(codes.get(0), codes.get(1)), MODEL));
        handler.handle(checked(q2, 0.01, false, List.of(codes.get(0), "YOK-BOYLE-KOD"), MODEL));
        handler.handle(checked(rejected, 0.01, false, List.of(codes.get(0)), MODEL));
        assertEquals(codes, topicCodes(q1));
        assertEquals(List.of(codes.get(0)), topicCodes(q2)); // bilinmeyen kod atlanır
        assertEquals(List.of(), topicCodes(rejected)); // reddedilen soruya konu yazılmaz
        assertEquals(MODEL, jdbc.queryForObject("SELECT topics_model FROM product_questions WHERE id = ?",
                String.class, q1));

        // Müşteri süzgeci: konu sayıları ve konuya göre liste.
        var counts = questions.topics(product, null);
        assertEquals(2, counts.size());
        assertEquals(2, counts.get(0).count());
        long second = counts.get(1).id();
        var filtered = questions.list(product, null, 0, 10, second);
        assertEquals(1, filtered.total());
        assertEquals(q1, filtered.items().get(0).id());
        assertEquals(2, questions.list(product, null, 0, 10, null).total());

        // Yeni yanıt konuları değiştirir; eski servis (konu yok) konulara dokunmaz.
        handler.handle(checked(q1, 0.01, false, List.of(codes.get(1)), MODEL));
        assertEquals(List.of(codes.get(1)), topicCodes(q1));
        handler.handle(checked(q1, 0.01, false, null, "kufur-v2"));
        assertEquals(List.of(codes.get(1)), topicCodes(q1));
        assertEquals(MODEL, jdbc.queryForObject("SELECT topics_model FROM product_questions WHERE id = ?",
                String.class, q1));
    }

    @Test
    void oldServiceAnswerKeepsQuestionDueForTopics() {
        long pending = question("PENDING", null);
        handler.handle(checked(pending, 0.01, false, null, "kufur-v2"));
        assertNotNull(row(pending).get("ai_checked_at")); // puan yazıldı
        QuestionCheckRequester requester = requester(mock(RabbitTemplate.class));
        requestUntilSent(requester, pending); // konular için yeniden sorulur
    }
}
