package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.review.service.ProductTypes;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Analiz olaylarını uygular.
 * <p>
 * Çelişki kararı (sahibin kuralı):
 * <ul>
 *   <li>1-2 ve 4-5 yıldız: duygu modeli ya da çelişki modeli (biri ya da ikisi) çelişki derse QUEUE (admin kontrol
 *       eder, karar verene kadar sayılır); hiçbiri demezse OK. İki model çoğunlukla aynı yorumları işaretlediği için
 *       sahip 2026-12-05'te otomatik çıkarmayı (EXCLUDED) kaldırdı; son söz her zaman admindedir.</li>
 *   <li>3 yıldız: aynı kural. Duygu çelişkisi burada "metin çok olumsuz ya da çok olumlu" demektir (servis
 *       {@code duygu-v2b-3y} ve sonrası; sahip kararı 2026-12-09). Eski servis 3 yıldızda hep false gönderir.</li>
 * </ul>
 * EXCLUDED durumu yalnız eski kayıtlar için okunur; yeni analiz bu durumu üretmez.
 * Sonuç yalnız yorumun şu anki (puan, metin) imzasına aitse uygulanır; yorum değiştiyse olay yok sayılır (yeni
 * analiz zaten istenir). Admin bu imza için karar verdiyse (ADMIN_OK / ADMIN_MISMATCH) çelişki durumu ezilmez.
 * Kilit sırası her yerdeki gibi: ürün sayı satırı → yorum.
 */
@Component
public class ReviewAnalysisHandler {
    private static final Logger log = LoggerFactory.getLogger(ReviewAnalysisHandler.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final ReviewStatsService stats;
    private final ReviewSummaries summaries;
    private final ProductTypes productTypes;
    /** Yeniden inceleme işaretini kaldıran model sürümü (review-ai-service VERSION). Boşsa her sonuç kaldırır. */
    private final String expectedModel;

    public ReviewAnalysisHandler(NamedParameterJdbcTemplate jdbc, ReviewStatsService stats, ReviewSummaries summaries,
                                 ProductTypes productTypes,
                                 @Value("${review-ai.analysis.expected-model:}") String expectedModel) {
        this.jdbc = jdbc;
        this.stats = stats;
        this.summaries = summaries;
        this.productTypes = productTypes;
        this.expectedModel = expectedModel.strip();
    }

    @Transactional
    public void handle(ReviewAnalysisEvent event) {
        switch (event) {
            case ReviewAnalysisEvent.Analyzed analyzed -> analyzed(analyzed);
            case ReviewAnalysisEvent.Failed failed ->
                    log.warn("Yorum {} analiz edilemedi ({}); istek süresi dolunca yeniden gönderilir",
                            failed.reviewId(), failed.reason());
            case ReviewAnalysisEvent.TopicsProposed proposed -> proposed(proposed);
        }
    }

    /** Durum kuralı; test edilebilsin diye ayrı. */
    public static String mismatchState(int rating, boolean sentimentMismatch, boolean modelMismatch) {
        return sentimentMismatch || modelMismatch ? "QUEUE" : "OK";
    }

    private void analyzed(ReviewAnalysisEvent.Analyzed e) {
        MapSqlParameterSource p = new MapSqlParameterSource("id", e.reviewId());
        List<Long> product = jdbc.queryForList("SELECT product_id FROM product_reviews WHERE id = :id", p, Long.class);
        if (product.isEmpty()) {
            throw ReviewAiEventException.deadLetter("Analiz olayındaki yorum yok");
        }
        long productId = product.getFirst();
        stats.lockStats(productId);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT rating, md5(rating || ':' || body) AS current_input, analysis_input, mismatch_state,
                       topics_fixed_input
                  FROM product_reviews WHERE id = :id FOR UPDATE""", p);
        Map<String, Object> r = rows.getFirst();
        if (!e.inputHash().equals(r.get("current_input"))) {
            log.info("Yorum {} analiz sonucu eski metne ait; yok sayıldı", e.reviewId());
            return;
        }
        int rating = ((Number) r.get("rating")).intValue();
        boolean adminDecided = e.inputHash().equals(r.get("analysis_input"))
                && String.valueOf(r.get("mismatch_state")).startsWith("ADMIN_");
        String state = adminDecided ? (String) r.get("mismatch_state")
                : mismatchState(rating, e.sentimentMismatch(), e.modelMismatch());
        jdbc.update("""
                UPDATE product_reviews
                   SET analysis_input = :input, analyzed_at = now(), analysis_model = :model,
                       analysis_rerun_since = CASE WHEN :expected = '' OR :model = :expected THEN NULL
                                                   ELSE analysis_rerun_since END,
                       mismatch_state = :state, mismatch_score = :score, sentiment_positive = :sentiment,
                       offensive_score = :offensive
                 WHERE id = :id""", p.addValue("input", e.inputHash()).addValue("model", e.modelVersion()).addValue("expected", expectedModel)
                .addValue("state", state).addValue("score", e.mismatchScore())
                .addValue("sentiment", e.sentimentPositive()).addValue("offensive", e.offensiveScore()));
        // Bu metin ilk kez analiz ediliyor mu (yeni ya da düzenlenmiş yorum). Model değişince yapılan yeniden analiz
        // eski yorumları "ilgisiz" diye çekmez (sahip kararı 2026-12-11: mevcut yorumlar kalır).
        boolean firstAnalysis = !e.inputHash().equals(r.get("analysis_input"));
        boolean pulled = e.offensive() && pull(p, "AI_OFFENSIVE", false);
        if (!e.inputHash().equals(r.get("topics_fixed_input"))) {
            // Model konuları ve eski metne ait admin düzeltmeleri yenilenir; onaylanmış yapay zekâ konularının
            // (keşif) bağları korunur.
            jdbc.update("""
                    DELETE FROM product_review_topics
                     WHERE review_id = :id
                       AND (source = 'ADMIN' OR topic_id IN (SELECT id FROM review_topics WHERE origin = 'SEED'))""", p);
            if (!e.topics().isEmpty()) {
                // Birleştirilmiş konunun kodu, birleştirildiği açık konuya gider; kapalı ya da bilinmeyen kod atlanır.
                jdbc.update("""
                        INSERT INTO product_review_topics (review_id, topic_id, source)
                        SELECT DISTINCT :id, coalesce(m.id, t.id), 'AI'
                          FROM review_topics t
                          LEFT JOIN review_topics m ON m.id = t.merged_into AND m.status = 'ACTIVE'
                         WHERE t.code IN (:codes)
                           AND (t.status = 'ACTIVE' OR m.id IS NOT NULL)
                        ON CONFLICT DO NOTHING""", p.addValue("codes", e.topics()));
            }
        }
        if (firstAnalysis && offProduct(productId, p)) {
            pulled |= pull(p, "AI_OFF_PRODUCT", true);
        }
        stats.recompute(productId);
        if (pulled) {
            // Admin gizlemesindeki gibi: çekilen metni içerebilecek yapay zekâ özeti aynı transaction'da kapatılır.
            summaries.suppressAfterHide(productId);
        }
    }

    /**
     * Kötü içerik modeli şüphelendi: yayındaki yorum incelemeye (IN_REVIEW) çekilir, sebep AI_OFFENSIVE eklenir (sahip
     * kararı 2026-12-08: yorum hemen yayına girer, kelime listesinin kaçırdığını yapay zekâ geri çeker; silme ya da ret
     * yok, son söz admindedir). Admin bu sürümü kendisi yayımladıysa (onay ya da gizlemeyi geri alma:
     * moderated_at >= updated_at) yeniden çekilmez; sahibi sonra düzenlerse updated_at ilerler ve yeni metin yine
     * denetlenir. updated_at değişir: admin ekranındaki sürüm kontrolü (409) eski görünümle karar verilmesini engeller.
     * Çağıran ürün sayı satırını ve yorumu kilitlemiştir; sayılar en sonda yeniden hesaplanır. Aynı kural
     * AI_OFF_PRODUCT (ürünle ilgisiz) için de kullanılır.
     *
     * @param reason       eklenecek sebep kodu (AI_OFFENSIVE ya da AI_OFF_PRODUCT)
     * @param alsoInReview incelemedeki yoruma da sebep eklenir (kötü içerikle çekilen yorumda "ilgisiz" de görünsün)
     */
    private boolean pull(MapSqlParameterSource p, String reason, boolean alsoInReview) {
        int pulled = jdbc.update("""
                UPDATE product_reviews
                   SET status = 'IN_REVIEW', updated_at = now(),
                       filter_reasons = CASE WHEN coalesce(filter_reasons, '') = '' THEN :reason
                                             WHEN (',' || filter_reasons || ',') LIKE '%,' || :reason || ',%'
                                                  THEN filter_reasons
                                             ELSE filter_reasons || ',' || :reason END
                 WHERE id = :id AND status IN (:from)
                   AND NOT (moderated_at IS NOT NULL AND moderated_at >= updated_at)""",
                new MapSqlParameterSource("id", p.getValue("id")).addValue("reason", reason)
                        .addValue("from", alsoInReview ? List.of("PUBLISHED", "IN_REVIEW") : List.of("PUBLISHED")));
        if (pulled > 0) {
            log.info("Yorum {} incelemeye çekildi ({})", p.getValue("id"), reason);
        }
        return pulled > 0;
    }

    /**
     * Ürünle ilgisiz yorum (sahip kararı 2026-12-11): yorumun konularının hiçbiri ürünün türüne uymuyor, ör. telefona
     * yalnız "Lezzet" konulu yorum. Ret yok; aynı kuralla incelemeye çekilir, son söz admindedir. Ürünün ya da konunun
     * türü bilinmiyorsa çekilmez (bkz. {@link ProductTypes}).
     */
    private boolean offProduct(long productId, MapSqlParameterSource p) {
        List<String> topicTypes = jdbc.query("""
                SELECT t.product_types FROM product_review_topics pt
                  JOIN review_topics t ON t.id = pt.topic_id AND t.status = 'ACTIVE'
                 WHERE pt.review_id = :id""", new MapSqlParameterSource("id", p.getValue("id")),
                (rs, i) -> rs.getString(1));
        return !topicTypes.isEmpty() && ProductTypes.offProduct(productTypes.ofProduct(productId), topicTypes);
    }

    private void proposed(ReviewAnalysisEvent.TopicsProposed e) {
        int created = 0;
        for (ReviewAnalysisEvent.Proposal proposal : e.proposals()) {
            MapSqlParameterSource p = new MapSqlParameterSource("name", proposal.name());
            Boolean exists = jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM review_topics
                                    WHERE lower(name) = lower(:name) AND status IN ('PROPOSED', 'ACTIVE'))""",
                    p, Boolean.class);
            if (Boolean.TRUE.equals(exists)) {
                continue;
            }
            String code = "AI-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
            Long topicId = jdbc.queryForObject("""
                    INSERT INTO review_topics (code, name, status, origin, product_types, keywords, proposed_count)
                    VALUES (:code, :name, 'PROPOSED', 'AI', :types, :keywords, :count)
                    RETURNING id""", p.addValue("code", code)
                    .addValue("types", joined(proposal.productTypes()))
                    .addValue("keywords", joined(proposal.keywords()))
                    .addValue("count", proposal.reviewIds().size()), Long.class);
            jdbc.update("""
                    INSERT INTO product_review_topics (review_id, topic_id, source)
                    SELECT r.id, :topicId, 'AI' FROM product_reviews r WHERE r.id IN (:ids)
                    ON CONFLICT DO NOTHING""", new MapSqlParameterSource("topicId", topicId)
                    .addValue("ids", proposal.reviewIds()));
            created++;
        }
        log.info("Yapay zekâ {} yeni konu önerdi ({} öneri geldi)", created, e.proposals().size());
    }

    /** Virgülle birleştirir; sütun sınırına (400) sığmayan sondaki öğeler atılır. Boşsa null. */
    static String joined(List<String> items) {
        StringBuilder out = new StringBuilder();
        for (String item : items) {
            if (out.length() + item.length() + 2 > 400) {
                break;
            }
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(item);
        }
        return out.isEmpty() ? null : out.toString();
    }
}
