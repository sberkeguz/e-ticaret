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
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Soru denetimi isteği ve yanıtı: istek bir kez gider, puan yazılır, kötüyse etiket eklenir, karar adminde kalır. */
@IntegrationTest
class QuestionCheckAiIntegrationTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate named;
    @Autowired private QuestionCheckHandler handler;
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
        return new QuestionCheckEvents.Checked(UUID.randomUUID().toString(), id, score, offensive, "kufur-v1");
    }

    @Test
    void onlyPendingQuestionsAreAskedOnceAndNotWhenBrokerFails() {
        long pending = question("PENDING", null);
        long rejected = question("REJECTED", "PROFANITY_SEVERE");
        long published = question("PUBLISHED", null);
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("broker kapalı")));
        new QuestionCheckRequester(named, broken, json, Duration.ofHours(6)).requestDue();
        assertNull(row(pending).get("ai_requested_at"));

        QuestionCheckRequester requester = new QuestionCheckRequester(named, mock(RabbitTemplate.class), json,
                Duration.ofHours(6));
        requestUntilSent(requester, pending);
        Object sentAt = row(pending).get("ai_requested_at");
        for (int i = 0; i < 50; i++) {
            requester.requestDue();
        }
        assertEquals(sentAt, row(pending).get("ai_requested_at")); // yanıt beklenirken yinelenmez
        assertNull(row(rejected).get("ai_requested_at"));
        assertNull(row(published).get("ai_requested_at"));

        // Yanıt geldi: bir daha sorulmaz.
        handler.handle(checked(pending, 0.01, false));
        jdbc.update("UPDATE product_questions SET ai_requested_at = NULL WHERE id = ?", pending);
        for (int i = 0; i < 50; i++) {
            requester.requestDue();
        }
        assertNull(row(pending).get("ai_requested_at"));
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
}
