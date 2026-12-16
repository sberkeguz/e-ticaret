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
 * Küfür modelinin soru puanını yazar. Puan her durumda saklanır; model kötü bulduysa ve soru hâlâ bekliyorsa
 * AI_OFFENSIVE etiketi eklenir. Soru hiçbir zaman otomatik reddedilmez ya da yayınlanmaz: kararı admin verir.
 * Yok sayılan durumlar (ack edilir): soru yok, zaten denetlenmiş (aynı yanıt iki kez geldi).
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
        if (rows.isEmpty() || rows.get(0).get("ai_checked_at") != null) {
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
