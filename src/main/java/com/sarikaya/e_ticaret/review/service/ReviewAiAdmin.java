package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.audit.service.AdminAudit;
import com.sarikaya.e_ticaret.review.ReviewException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Admin: çelişki kuyruğu ve kararları, konu yönetimi (ad değiştir, kapat, birleştir, öneriyi onayla/reddet) ve yorum
 * konusunu düzeltme. Admin kararları ve düzeltmeleri review_ai_feedback'e o anki puan ve metinle yazılır (modelin
 * sonraki eğitimi). Karar ve düzeltme yorumun belirli bir (puan, metin) imzasına verilir: yorum bu arada değiştiyse
 * 409 (admin güncel hâli görüp yeniden karar verir). Satır silinmez; konu kapatma ve birleştirme geri izlenebilir.
 */
@Service
public class ReviewAiAdmin {
    public static final int MAX_PAGE_SIZE = 50;
    private static final Set<String> LIST_STATES = Set.of("QUEUE", "EXCLUDED", "ADMIN_MISMATCH", "ADMIN_OK");
    private static final Pattern NAME = Pattern.compile("[^\\p{Cc}\\p{Cf}]{2,60}");
    private static final String TARGET_TYPE = "REVIEW";

    private final NamedParameterJdbcTemplate jdbc;
    private final ReviewStatsService stats;
    private final AdminAudit audit;

    public ReviewAiAdmin(NamedParameterJdbcTemplate jdbc, ReviewStatsService stats, AdminAudit audit) {
        this.jdbc = jdbc;
        this.stats = stats;
        this.audit = audit;
    }

    public record MismatchItem(long reviewId, long productId, String productName, int rating, String text,
                               String state, Double mismatchScore, Double sentimentPositive, Instant analyzedAt,
                               String inputHash) {
    }

    public record MismatchPage(List<MismatchItem> items, long total) {
    }

    public record Topic(long id, String code, String name, String status, String origin, String productTypes,
                        String keywords, Integer proposedCount, Long mergedInto, int reviewCount) {
    }

    public record TopicRef(long id, String name) {
    }

    public record ReviewAnalysis(long reviewId, int rating, String text, String inputHash, boolean analyzed,
                                 String mismatchState, Double mismatchScore, Double sentimentPositive,
                                 boolean topicsFixed, List<TopicRef> topics) {
    }

    // ---- çelişki

    @Transactional(readOnly = true)
    public MismatchPage mismatches(String stateParam, Integer pageParam, Integer sizeParam) {
        String state = stateParam == null || stateParam.isBlank() ? "QUEUE" : stateParam;
        if (!LIST_STATES.contains(state)) {
            throw ReviewException.badRequest("INVALID_PARAMETER", "Durum QUEUE, EXCLUDED, ADMIN_MISMATCH ya da ADMIN_OK olmalıdır.");
        }
        int size = Math.clamp(sizeParam == null ? 20 : sizeParam, 1, MAX_PAGE_SIZE);
        int page = Math.max(pageParam == null ? 0 : pageParam, 0);
        String where = " " + """
                WHERE r.status = 'PUBLISHED' AND r.mismatch_state = :state
                  AND r.analysis_input = md5(r.rating || ':' || r.body)""";
        MapSqlParameterSource p = new MapSqlParameterSource("state", state).addValue("limit", size)
                .addValue("offset", (long) page * size);
        Long total = jdbc.queryForObject("SELECT count(*) FROM product_reviews r" + where, p, Long.class);
        List<MismatchItem> items = jdbc.query("""
                SELECT r.id, r.product_id, p.name, r.rating, r.body, r.mismatch_state, r.mismatch_score,
                       r.sentiment_positive, r.analyzed_at, r.analysis_input
                  FROM product_reviews r JOIN products p ON p.id = r.product_id""" + where + """

                 ORDER BY r.analyzed_at, r.id LIMIT :limit OFFSET :offset""", p, (rs, i) -> new MismatchItem(
                rs.getLong("id"), rs.getLong("product_id"), rs.getString("name"), rs.getInt("rating"),
                rs.getString("body"), rs.getString("mismatch_state"), rs.getObject("mismatch_score", Double.class),
                rs.getObject("sentiment_positive", Double.class), rs.getTimestamp("analyzed_at").toInstant(),
                rs.getString("analysis_input")));
        return new MismatchPage(items, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public long queueCount() {
        Long n = jdbc.queryForObject("""
                SELECT count(*) FROM product_reviews
                 WHERE status = 'PUBLISHED' AND mismatch_state = 'QUEUE'
                   AND analysis_input = md5(rating || ':' || body)""", new MapSqlParameterSource(), Long.class);
        return n == null ? 0 : n;
    }

    /** decision: MISMATCH ("Çelişki var": yıldız ortalamaya girmez) ya da NO_MISMATCH ("Çelişki yok": sayılır). */
    @Transactional
    public ReviewAnalysis decide(long adminId, long reviewId, String decision, String inputHash) {
        String state = switch (decision == null ? "" : decision) {
            case "MISMATCH" -> "ADMIN_MISMATCH";
            case "NO_MISMATCH" -> "ADMIN_OK";
            default -> throw ReviewException.badRequest("INVALID_PARAMETER", "Karar MISMATCH ya da NO_MISMATCH olmalıdır.");
        };
        Map<String, Object> r = lockCurrent(reviewId, inputHash);
        if (!inputHash.equals(r.get("analysis_input"))) {
            throw ReviewException.conflict("NOT_ANALYZED", "Yorumun bu hâli henüz incelenmedi.");
        }
        MapSqlParameterSource p = new MapSqlParameterSource("id", reviewId).addValue("state", state);
        jdbc.update("UPDATE product_reviews SET mismatch_state = :state WHERE id = :id", p);
        feedback(reviewId, "MISMATCH", r, "MISMATCH".equals(decision) ? "C" : "U", adminId);
        stats.recompute(((Number) r.get("product_id")).longValue());
        audit.record(adminId, "REVIEW_MISMATCH_DECISION", TARGET_TYPE, String.valueOf(reviewId),
                Map.of("decision", decision, "previous", String.valueOf(r.get("mismatch_state"))));
        return analysis(reviewId);
    }

    // ---- yorumun analizi ve konu düzeltme

    @Transactional(readOnly = true)
    public ReviewAnalysis analysis(long reviewId) {
        List<ReviewAnalysis> rows = jdbc.query("""
                SELECT id, rating, body, md5(rating || ':' || body) AS current_input, analysis_input,
                       mismatch_state, mismatch_score, sentiment_positive, topics_fixed_input
                  FROM product_reviews WHERE id = :id""", new MapSqlParameterSource("id", reviewId), (rs, i) -> {
            String current = rs.getString("current_input");
            return new ReviewAnalysis(rs.getLong("id"), rs.getInt("rating"), rs.getString("body"), current,
                    current != null && current.equals(rs.getString("analysis_input")), rs.getString("mismatch_state"),
                    rs.getObject("mismatch_score", Double.class), rs.getObject("sentiment_positive", Double.class),
                    current != null && current.equals(rs.getString("topics_fixed_input")), List.of());
        });
        if (rows.isEmpty()) {
            throw ReviewException.reviewNotFound();
        }
        ReviewAnalysis a = rows.getFirst();
        List<TopicRef> topics = jdbc.query("""
                SELECT t.id, t.name FROM product_review_topics pt JOIN review_topics t ON t.id = pt.topic_id
                 WHERE pt.review_id = :id AND t.status = 'ACTIVE' ORDER BY t.name""",
                new MapSqlParameterSource("id", reviewId), (rs, i) -> new TopicRef(rs.getLong("id"), rs.getString("name")));
        return new ReviewAnalysis(a.reviewId(), a.rating(), a.text(), a.inputHash(), a.analyzed(), a.mismatchState(),
                a.mismatchScore(), a.sentimentPositive(), a.topicsFixed(), topics);
    }

    /** Yorumun konularını admin belirler (yalnız açık konular). Sonraki model sonucu bu metin için ezmez. */
    @Transactional
    public ReviewAnalysis setTopics(long adminId, long reviewId, List<Long> topicIds, String inputHash) {
        if (topicIds == null || topicIds.size() > 30) {
            throw ReviewException.badRequest("INVALID_PARAMETER", "En çok 30 konu seçilebilir.");
        }
        Set<Long> ids = new LinkedHashSet<>(topicIds);
        Map<String, Object> r = lockCurrent(reviewId, inputHash);
        List<String> codes = ids.isEmpty() ? List.of() : jdbc.queryForList(
                "SELECT code FROM review_topics WHERE id IN (:ids) AND status = 'ACTIVE' ORDER BY code",
                new MapSqlParameterSource("ids", ids), String.class);
        if (codes.size() != ids.size()) {
            throw ReviewException.badRequest("INVALID_TOPIC", "Seçilen konulardan biri yok ya da kapalı.");
        }
        MapSqlParameterSource p = new MapSqlParameterSource("id", reviewId).addValue("input", inputHash);
        jdbc.update("DELETE FROM product_review_topics WHERE review_id = :id", p);
        if (!ids.isEmpty()) {
            jdbc.update("""
                    INSERT INTO product_review_topics (review_id, topic_id, source)
                    SELECT :id, t.id, 'ADMIN' FROM review_topics t WHERE t.id IN (:ids)""", p.addValue("ids", ids));
        }
        jdbc.update("UPDATE product_reviews SET topics_fixed_input = :input WHERE id = :id", p);
        feedback(reviewId, "TOPICS", r, String.join(",", codes), adminId);
        audit.record(adminId, "REVIEW_TOPICS_SET", TARGET_TYPE, String.valueOf(reviewId), Map.of("topics", codes));
        return analysis(reviewId);
    }

    // ---- konular

    @Transactional(readOnly = true)
    public List<Topic> topics() {
        return jdbc.query("""
                SELECT t.id, t.code, t.name, t.status, t.origin, t.product_types, t.keywords, t.proposed_count,
                       t.merged_into,
                       (SELECT count(*) FROM product_review_topics pt JOIN product_reviews r ON r.id = pt.review_id
                         WHERE pt.topic_id = t.id AND r.status = 'PUBLISHED') AS review_count
                  FROM review_topics t
                 ORDER BY CASE t.status WHEN 'PROPOSED' THEN 0 WHEN 'ACTIVE' THEN 1 ELSE 2 END, t.name""",
                new MapSqlParameterSource(), (rs, i) -> new Topic(rs.getLong("id"), rs.getString("code"),
                        rs.getString("name"), rs.getString("status"), rs.getString("origin"),
                        rs.getString("product_types"), rs.getString("keywords"),
                        rs.getObject("proposed_count", Integer.class), rs.getObject("merged_into", Long.class),
                        rs.getInt("review_count")));
    }

    @Transactional
    public Topic rename(long adminId, long topicId, String rawName) {
        String name = rawName == null ? "" : rawName.strip().replaceAll("\\s+", " ");
        if (!NAME.matcher(name).matches()) {
            throw ReviewException.badRequest("INVALID_NAME", "Konu adı 2-60 karakter olmalıdır.");
        }
        Map<String, Object> t = lockTopic(topicId);
        requireStatus(t, "ACTIVE", "PROPOSED");
        try {
            jdbc.update("UPDATE review_topics SET name = :name, updated_at = now() WHERE id = :id",
                    new MapSqlParameterSource("id", topicId).addValue("name", name));
        } catch (DuplicateKeyException duplicate) {
            throw ReviewException.conflict("DUPLICATE_NAME", "Bu adda açık bir konu zaten var.");
        }
        audit.record(adminId, "REVIEW_TOPIC_RENAME", "REVIEW_TOPIC", String.valueOf(topicId),
                Map.of("from", String.valueOf(t.get("name")), "to", name));
        return topic(topicId);
    }

    /** Konuyu kapatır (silmez): mağazada görünmez, model atamaz; bağlar ve geçmiş durur. */
    @Transactional
    public Topic close(long adminId, long topicId) {
        requireStatus(lockTopic(topicId), "ACTIVE");
        setStatus(topicId, "CLOSED", null);
        audit.record(adminId, "REVIEW_TOPIC_CLOSE", "REVIEW_TOPIC", String.valueOf(topicId), Map.of());
        return topic(topicId);
    }

    /** source konusunun yorumları target'a da bağlanır, source kapanır; model source'u gelecekte target'a yazar. */
    @Transactional
    public Topic merge(long adminId, long sourceId, Long targetId) {
        if (targetId == null || targetId == sourceId) {
            throw ReviewException.badRequest("INVALID_PARAMETER", "Birleştirilecek başka bir konu seçin.");
        }
        // Kilit sırası id'ye göre: iki admin ters yönde birleştirirse kilitlenme olmasın.
        Map<String, Object> source = sourceId < targetId ? lockTopic(sourceId) : null;
        Map<String, Object> target = lockTopic(targetId);
        source = source == null ? lockTopic(sourceId) : source;
        requireStatus(source, "ACTIVE");
        requireStatus(target, "ACTIVE");
        MapSqlParameterSource p = new MapSqlParameterSource("source", sourceId).addValue("target", targetId);
        jdbc.update("""
                INSERT INTO product_review_topics (review_id, topic_id, source)
                SELECT review_id, :target, source FROM product_review_topics WHERE topic_id = :source
                ON CONFLICT DO NOTHING""", p);
        // Soru konuları da hedefe geçer (yoksa birleştirilen konunun soruları süzgeçten düşer). Eski satır kalır,
        // yorumlardaki gibi; kapalı konu zaten süzgeçte görünmez.
        jdbc.update("""
                INSERT INTO product_question_topics (question_id, topic_id)
                SELECT question_id, :target FROM product_question_topics WHERE topic_id = :source
                ON CONFLICT DO NOTHING""", p);
        // Daha önce source'a birleştirilmiş konular da target'a yönelir.
        jdbc.update("UPDATE review_topics SET merged_into = :target, updated_at = now() WHERE merged_into = :source", p);
        setStatus(sourceId, "CLOSED", targetId);
        audit.record(adminId, "REVIEW_TOPIC_MERGE", "REVIEW_TOPIC", String.valueOf(sourceId),
                Map.of("into", String.valueOf(targetId)));
        return topic(targetId);
    }

    @Transactional
    public Topic approve(long adminId, long topicId) {
        requireStatus(lockTopic(topicId), "PROPOSED");
        setStatus(topicId, "ACTIVE", null);
        audit.record(adminId, "REVIEW_TOPIC_APPROVE", "REVIEW_TOPIC", String.valueOf(topicId), Map.of());
        return topic(topicId);
    }

    @Transactional
    public Topic reject(long adminId, long topicId) {
        requireStatus(lockTopic(topicId), "PROPOSED");
        setStatus(topicId, "REJECTED", null);
        audit.record(adminId, "REVIEW_TOPIC_REJECT", "REVIEW_TOPIC", String.valueOf(topicId), Map.of());
        return topic(topicId);
    }

    // ---- yardımcılar

    /** Yorumu kilitler (ürün → yorum sırası) ve imzanın güncel olduğunu doğrular. */
    private Map<String, Object> lockCurrent(long reviewId, String inputHash) {
        if (inputHash == null || !inputHash.matches("[0-9a-f]{32}")) {
            throw ReviewException.badRequest("INVALID_PARAMETER", "inputHash eksik.");
        }
        MapSqlParameterSource p = new MapSqlParameterSource("id", reviewId);
        List<Long> product = jdbc.queryForList("SELECT product_id FROM product_reviews WHERE id = :id", p, Long.class);
        if (product.isEmpty()) {
            throw ReviewException.reviewNotFound();
        }
        stats.lockStats(product.getFirst());
        Map<String, Object> r = jdbc.queryForMap("""
                SELECT product_id, rating, body, status, mismatch_state, analysis_input,
                       md5(rating || ':' || body) AS current_input
                  FROM product_reviews WHERE id = :id FOR UPDATE""", p);
        if (!"PUBLISHED".equals(r.get("status")) || r.get("body") == null) {
            throw ReviewException.conflict("NOT_PUBLISHED", "Yorum yayında değil ya da metni yok.");
        }
        if (!inputHash.equals(r.get("current_input"))) {
            throw ReviewException.conflict("REVIEW_CHANGED", "Yorum siz bakarken değişti; sayfayı yenileyin.");
        }
        return r;
    }

    private void feedback(long reviewId, String kind, Map<String, Object> r, String label, long adminId) {
        jdbc.update("""
                INSERT INTO review_ai_feedback (review_id, kind, rating, body, label, admin_id)
                VALUES (:id, :kind, :rating, :body, :label, :admin)""", new MapSqlParameterSource("id", reviewId)
                .addValue("kind", kind).addValue("rating", ((Number) r.get("rating")).intValue())
                .addValue("body", r.get("body")).addValue("label", label).addValue("admin", adminId));
    }

    private Map<String, Object> lockTopic(long topicId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, status FROM review_topics WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", topicId));
        if (rows.isEmpty()) {
            throw ReviewException.badRequest("TOPIC_NOT_FOUND", "Konu bulunamadı.");
        }
        return rows.getFirst();
    }

    private static void requireStatus(Map<String, Object> topic, String... allowed) {
        for (String s : allowed) {
            if (s.equals(topic.get("status"))) {
                return;
            }
        }
        throw ReviewException.conflict("TOPIC_STATE", "Konu bu işlem için uygun durumda değil.");
    }

    private void setStatus(long topicId, String status, Long mergedInto) {
        jdbc.update("UPDATE review_topics SET status = :status, merged_into = :merged, updated_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", topicId).addValue("status", status).addValue("merged", mergedInto));
    }

    private Topic topic(long topicId) {
        return topics().stream().filter(t -> t.id() == topicId).findFirst().orElseThrow();
    }
}
