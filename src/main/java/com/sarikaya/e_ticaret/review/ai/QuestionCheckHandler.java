package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.question.ProductQuestionService;
import com.sarikaya.e_ticaret.review.filter.FilterReason;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Soru denetiminin sonucunu yazar.
 * <ul>
 *   <li>Küfür puanı yalnız ilk yanıtta saklanır; model kötü bulduysa ve soru hâlâ bekliyorsa AI_OFFENSIVE etiketi
 *       eklenir. Soru hiçbir zaman otomatik reddedilmez ya da yayınlanmaz: kararı admin verir.</li>
 *   <li>Konular (yanıtta varsa) her yanıtta yenilenir: eski konular silinir, kodlar yorumlardaki gibi açık konuya
 *       eşlenir (birleştirilmiş konu birleştiği konuya; kapalı ya da bilinmeyen kod atlanır). Reddedilen soruya konu
 *       yazılmaz. topics_model yanıtın model sürümü olur.</li>
 * </ul>
 * Yok sayılan durumlar (ack edilir): soru yok; zaten denetlenmiş ve yanıtta konu yok (eski servis sürümü).
 */
@Component
public class QuestionCheckHandler {
    private final NamedParameterJdbcTemplate jdbc;

    public QuestionCheckHandler(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void handle(QuestionCheckEvents.Checked event) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT status, filter_reasons, ai_checked_at FROM product_questions WHERE id = :id FOR UPDATE""",
                new MapSqlParameterSource("id", event.questionId()));
        if (rows.isEmpty()) {
            return;
        }
        MapSqlParameterSource id = new MapSqlParameterSource("id", event.questionId());
        if (event.topics() != null && !"REJECTED".equals(rows.get(0).get("status"))) {
            jdbc.update("DELETE FROM product_question_topics WHERE question_id = :id", id);
            if (!event.topics().isEmpty()) {
                jdbc.update("""
                        INSERT INTO product_question_topics (question_id, topic_id)
                        SELECT DISTINCT :id, coalesce(m.id, t.id)
                          FROM review_topics t
                          LEFT JOIN review_topics m ON m.id = t.merged_into AND m.status = 'ACTIVE'
                         WHERE t.code IN (:codes)
                           AND (t.status = 'ACTIVE' OR m.id IS NOT NULL)
                        ON CONFLICT DO NOTHING""", new MapSqlParameterSource("id", event.questionId())
                        .addValue("codes", event.topics()));
            }
            jdbc.update("UPDATE product_questions SET topics_model = :model WHERE id = :id",
                    new MapSqlParameterSource("id", event.questionId()).addValue("model", event.modelVersion()));
        }
        if (rows.get(0).get("ai_checked_at") != null) {
            return;
        }
        List<String> reasons = new ArrayList<>(ProductQuestionService.splitReasons((String) rows.get(0).get("filter_reasons")));
        if (event.offensive() && "PENDING".equals(rows.get(0).get("status"))
                && !reasons.contains(FilterReason.AI_OFFENSIVE.name())) {
            reasons.add(FilterReason.AI_OFFENSIVE.name());
        }
        jdbc.update("""
                UPDATE product_questions SET offensive_score = :score, ai_checked_at = now(), filter_reasons = :reasons
                 WHERE id = :id""", new MapSqlParameterSource("score", (float) event.offensiveScore())
                .addValue("reasons", ProductQuestionService.joinReasons(reasons))
                .addValue("id", event.questionId()));
    }
}
