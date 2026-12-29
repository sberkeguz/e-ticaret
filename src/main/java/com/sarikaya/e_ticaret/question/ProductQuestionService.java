package com.sarikaya.e_ticaret.question;

import com.sarikaya.e_ticaret.audit.service.AdminAudit;
import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.exception.ResourceNotFoundException;
import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.filter.TextNormalizer;
import com.sarikaya.e_ticaret.review.service.DisplayNames;
import com.sarikaya.e_ticaret.review.service.ProductTypes;
import com.sarikaya.e_ticaret.review.service.ReviewProducts;
import com.sarikaya.e_ticaret.shipment.messaging.SafeText;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ürün soru-cevap. Herkes (misafir dahil) soru sorar; soru PENDING başlar ve mağazada görünmez. Admin cevap
 * yazınca PUBLISHED olur ve cevabıyla birlikte görünür. Admin reddederse (ya da yayındakini kaldırırsa)
 * REJECTED olur. Satırlar silinmez.
 * <p>
 * Soru kelime filtresinden geçmez (sahip kararı 2026-12-18: cevaplanana kadar kimse görmüyor). Bekleyen sorular
 * küfür yapay zekâsına sorulur ({@link com.sarikaya.e_ticaret.review.ai.QuestionCheckRequester}); kötü bulursa
 * yalnızca AI_OFFENSIVE etiketi eklenir. Otomatik ret yoktur. Adminin "küfür var / yok" kararı
 * ({@link #setOffensiveVerdict}) modelin sonraki eğitimi için saklanır, sorunun durumunu değiştirmez.
 * <p>
 * Admin işlemleri aynı transaction'da AdminAudit'e yazılır; ayrıntıda soru/cevap metni yoktur (yorum
 * moderasyonuyla aynı kural).
 */
@Service
public class ProductQuestionService {
    public static final String GUEST_NAME = "Misafir";
    static final String TARGET_TYPE = "PRODUCT_QUESTION";
    static final int MAX_PAGE_SIZE = 50;
    private static final Set<String> STATUSES = Set.of("PENDING", "PUBLISHED", "REJECTED");

    private final NamedParameterJdbcTemplate jdbc;
    private final ReviewProducts products;
    private final AdminAudit audit;
    private final ProductTypes productTypes;

    public ProductQuestionService(NamedParameterJdbcTemplate jdbc, ReviewProducts products, AdminAudit audit,
                                  ProductTypes productTypes) {
        this.jdbc = jdbc;
        this.products = products;
        this.audit = audit;
        this.productTypes = productTypes;
    }

    // ---- mağaza ----

    public record QuestionRequest(String question) {
    }

    /** version: admin'in gördüğü sürüm (AdminQuestion.version); uyuşmazsa 409 QUESTION_CHANGED. */
    public record AnswerRequest(String answer, Integer version) {
    }

    public record RejectRequest(Integer version) {
    }

    /** offensive: true = küfür var, false = küfür yok. */
    public record OffensiveVerdictRequest(Boolean offensive) {
    }

    /** Yayındaki soru ve cevabı. Sorana ait kimlik bilgisi yalnızca görünen addır. */
    public record PublicQuestion(long id, String question, String askerName, Instant askedAt, String answer,
                                 Instant answeredAt) {
    }

    /** Oturum açmış kullanıcının bu üründe henüz yayında olmayan kendi sorusu. */
    public record OwnQuestion(long id, String question, Instant askedAt, String status) {
    }

    public record QuestionPage(List<PublicQuestion> items, long total, int page, int size, List<OwnQuestion> mine) {
    }

    /** Konu süzgecinin bir seçeneği: ürünün yayındaki sorularında geçen açık konu ve soru sayısı. */
    public record QuestionTopicCount(long id, String name, int count) {
    }

    public record Asked(long id, String status) {
    }

    /** Ürün yoksa, pasifse ya da (admin olmayana) test ürünüyse 404. Hız sınırından önce çağrılır. */
    @Transactional(readOnly = true)
    public void requireAskable(long productId, User user) {
        products.requireVisible(productId, isAdmin(user));
    }

    @Transactional
    public Asked ask(long productId, User user, String rawQuestion) {
        String question = validateQuestion(rawQuestion);
        products.requireVisible(productId, isAdmin(user));
        String askerName = user == null ? GUEST_NAME
                : DisplayNames.compute(user.getFirstName(), user.getLastName(), NameDisplay.MASKED).text();
        Long id;
        try {
            id = jdbc.queryForObject("""
                    INSERT INTO product_questions (product_id, user_id, asker_name, question)
                    VALUES (:product, :user, :name, :question) RETURNING id""",
                    new MapSqlParameterSource()
                            .addValue("product", productId)
                            .addValue("user", user == null ? null : user.getId())
                            .addValue("name", askerName)
                            .addValue("question", question), Long.class);
        } catch (DataIntegrityViolationException e) {
            // Ürün ya da hesap tam bu sırada silindi (yabancı anahtar): sunucu hatası değil.
            throw new BadRequestException("Soru kaydedilemedi. Sayfayı yenileyip tekrar deneyin.");
        }
        return new Asked(id, "PENDING");
    }

    /** FilterReason adları, sıralı ve virgülle; boşsa null. */
    public static String joinReasons(java.util.Collection<String> names) {
        return names.isEmpty() ? null : String.join(",", new java.util.TreeSet<>(names));
    }

    public static List<String> splitReasons(String reasons) {
        return reasons == null || reasons.isBlank() ? List.of() : Arrays.asList(reasons.split(","));
    }

    @Transactional(readOnly = true)
    public QuestionPage list(long productId, User viewer, Integer page, Integer size, Long topic) {
        products.requireVisible(productId, isAdmin(viewer));
        int p = page == null || page < 0 ? 0 : page;
        int s = size == null || size < 1 ? 10 : Math.min(size, MAX_PAGE_SIZE);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("product", productId).addValue("limit", s).addValue("offset", (long) p * s)
                .addValue("topic", topic);
        // Konu süzgeci: yalnız açık konu; kapalı ya da önerilmiş konu boş liste verir.
        String where = """
                 WHERE q.product_id = :product AND q.status = 'PUBLISHED'
                   AND (CAST(:topic AS BIGINT) IS NULL
                        OR EXISTS (SELECT 1 FROM product_question_topics qt
                                     JOIN review_topics t ON t.id = qt.topic_id
                                    WHERE qt.question_id = q.id AND qt.topic_id = :topic AND t.status = 'ACTIVE'))""";
        Long total = jdbc.queryForObject("SELECT count(*) FROM product_questions q " + where, params, Long.class);
        List<PublicQuestion> items = jdbc.query(
                "SELECT q.id, q.question, q.asker_name, q.created_at, q.answer, q.answered_at FROM product_questions q "
                + where + " ORDER BY q.answered_at DESC, q.id DESC LIMIT :limit OFFSET :offset", params,
                (rs, i) -> new PublicQuestion(rs.getLong("id"), rs.getString("question"), rs.getString("asker_name"),
                        instant(rs.getObject("created_at", OffsetDateTime.class)), rs.getString("answer"),
                        instant(rs.getObject("answered_at", OffsetDateTime.class))));
        List<OwnQuestion> mine = viewer == null ? List.of() : jdbc.query("""
                SELECT id, question, created_at, status FROM product_questions
                 WHERE product_id = :product AND user_id = :user AND status <> 'PUBLISHED'
                 ORDER BY created_at DESC LIMIT 20""",
                new MapSqlParameterSource().addValue("product", productId).addValue("user", viewer.getId()),
                (rs, i) -> new OwnQuestion(rs.getLong("id"), rs.getString("question"),
                        instant(rs.getObject("created_at", OffsetDateTime.class)), rs.getString("status")));
        return new QuestionPage(items, total == null ? 0 : total, p, s, mine);
    }

    /**
     * Ürünün yayındaki sorularında geçen açık konular, çoktan aza (mağaza süzgeci). Yorum süzgecindeki gibi ürünün
     * türüne uymayan konu (ör. telefonda "Lezzet") gösterilmez; soru yerinde kalır.
     */
    @Transactional(readOnly = true)
    public List<QuestionTopicCount> topics(long productId, User viewer) {
        products.requireVisible(productId, isAdmin(viewer));
        Set<String> types = productTypes.ofProduct(productId);
        return jdbc.query("""
                SELECT t.id, t.name, t.product_types, count(*) AS question_count
                  FROM product_question_topics qt
                  JOIN review_topics t ON t.id = qt.topic_id AND t.status = 'ACTIVE'
                  JOIN product_questions q ON q.id = qt.question_id
                 WHERE q.product_id = :productId AND q.status = 'PUBLISHED'
                 GROUP BY t.id, t.name, t.product_types
                 ORDER BY question_count DESC, t.name""", new MapSqlParameterSource("productId", productId),
                (rs, i) -> ProductTypes.fits(types, rs.getString("product_types"))
                        ? new QuestionTopicCount(rs.getLong("id"), rs.getString("name"), rs.getInt("question_count"))
                        : null)
                .stream().filter(java.util.Objects::nonNull).toList();
    }

    // ---- admin ----

    /**
     * Admin görünümü: üye ise kullanıcı numarası da vardır (misafirde null). filterReasons: yapay zekâ
     * etiketi (AI_OFFENSIVE; 2026-12-18 öncesi sorularda kelime filtresi etiketleri de olabilir); offensiveScore:
     * yapay zekânın küfür puanı (sorulmadıysa null); offensiveVerdict: adminin kararı (verilmediyse null).
     */
    public record AdminQuestion(long id, long productId, String productName, Long userId, String askerName,
                                String question, String answer, String status, Instant askedAt,
                                Instant answeredAt, int version, List<String> filterReasons, Float offensiveScore,
                                Boolean offensiveVerdict) {
    }

    public record AdminQuestionPage(List<AdminQuestion> items, long total, int page, int size) {
    }

    @Transactional(readOnly = true)
    public AdminQuestionPage adminList(String status, Integer page, Integer size) {
        String st = status == null || status.isBlank() ? "PENDING" : status.trim().toUpperCase(java.util.Locale.ROOT);
        if (!STATUSES.contains(st)) {
            throw new BadRequestException("Geçersiz durum.");
        }
        int p = page == null || page < 0 ? 0 : page;
        int s = size == null || size < 1 ? 20 : Math.min(size, MAX_PAGE_SIZE);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("status", st).addValue("limit", s).addValue("offset", (long) p * s);
        Long total = jdbc.queryForObject("SELECT count(*) FROM product_questions WHERE status = :status", params,
                Long.class);
        // Bekleyenler en eskiden, diğerleri en yeniden.
        String order = st.equals("PENDING") ? "q.created_at ASC, q.id ASC" : "q.created_at DESC, q.id DESC";
        List<AdminQuestion> items = jdbc.query("""
                SELECT q.id, q.product_id, p.name AS product_name, q.user_id, q.asker_name, q.question, q.answer,
                       q.status, q.created_at, q.answered_at, q.version, q.filter_reasons, q.offensive_score,
                       q.offensive_verdict
                  FROM product_questions q JOIN products p ON p.id = q.product_id
                 WHERE q.status = :status ORDER BY %s LIMIT :limit OFFSET :offset""".formatted(order), params,
                (rs, i) -> new AdminQuestion(rs.getLong("id"), rs.getLong("product_id"), rs.getString("product_name"),
                        (Long) rs.getObject("user_id", Long.class), rs.getString("asker_name"),
                        rs.getString("question"), rs.getString("answer"), rs.getString("status"),
                        instant(rs.getObject("created_at", OffsetDateTime.class)),
                        instant(rs.getObject("answered_at", OffsetDateTime.class)), rs.getInt("version"),
                        splitReasons(rs.getString("filter_reasons")), rs.getObject("offensive_score", Float.class),
                        rs.getObject("offensive_verdict", Boolean.class)));
        return new AdminQuestionPage(items, total == null ? 0 : total, p, s);
    }

    @Transactional(readOnly = true)
    public long pendingCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM product_questions WHERE status = 'PENDING'",
                new MapSqlParameterSource(), Long.class);
        return n == null ? 0 : n;
    }

    /** Cevabı yazar ya da düzeltir ve soruyu yayınlar (bekleyen, yayındaki ya da reddedilmiş soruda). */
    @Transactional
    public AdminQuestion answer(User admin, long questionId, String rawAnswer, Integer version) {
        String answer = clean(rawAnswer, 2, 2000, "Cevap en az 2, en çok 2000 karakter olmalı.");
        Locked old = lock(questionId, version);
        jdbc.update("""
                UPDATE product_questions SET answer = :answer, status = 'PUBLISHED', answered_at = now(),
                       answered_by = :admin, version = version + 1 WHERE id = :id""",
                new MapSqlParameterSource().addValue("answer", answer).addValue("admin", admin.getId())
                        .addValue("id", questionId));
        audit(admin, old.status().equals("PUBLISHED") ? "QUESTION_ANSWER_EDIT" : "QUESTION_ANSWER", questionId, old,
                "PUBLISHED");
        return adminOne(questionId);
    }

    /** Bekleyen soruyu reddeder ya da yayındakini kaldırır. Cevap metni saklanır. */
    @Transactional
    public AdminQuestion reject(User admin, long questionId, Integer version) {
        Locked old = lock(questionId, version);
        if (!old.status().equals("REJECTED")) {
            jdbc.update("UPDATE product_questions SET status = 'REJECTED', version = version + 1 WHERE id = :id",
                    new MapSqlParameterSource("id", questionId));
            audit(admin, "QUESTION_REJECT", questionId, old, "REJECTED");
        }
        return adminOne(questionId);
    }

    /**
     * Adminin "bu soruda küfür var mı?" kararını saklar (küfür modelinin eğitim etiketi). Her durumdaki soruda
     * verilebilir ve değiştirilebilir. Sürüm artmaz: başka adminin yazmakta olduğu cevap 409 almaz.
     */
    @Transactional
    public AdminQuestion setOffensiveVerdict(User admin, long questionId, Boolean offensive) {
        if (offensive == null) {
            throw new BadRequestException("Karar eksik.");
        }
        int updated = jdbc.update("""
                UPDATE product_questions SET offensive_verdict = :verdict, offensive_verdict_at = now()
                 WHERE id = :id AND offensive_verdict IS DISTINCT FROM :verdict""",
                new MapSqlParameterSource("id", questionId).addValue("verdict", offensive));
        List<AdminQuestion> found = adminFind(questionId);
        if (found.isEmpty()) {
            throw new ResourceNotFoundException("Soru bulunamadı.");
        }
        if (updated > 0) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("productId", found.getFirst().productId());
            details.put("offensive", offensive);
            audit.record(admin.getId(), "QUESTION_OFFENSIVE_VERDICT", TARGET_TYPE, String.valueOf(questionId), details);
        }
        return found.getFirst();
    }

    private record Locked(long productId, String status) {
    }

    /**
     * Satırı kilitler ve admin'in gördüğü sürümle karşılaştırır. İki admin aynı soruyu açıp işlem yaparsa
     * ikincisi 409 alır; böylece bir cevap sessizce ezilmez, kaldırılan soru eski ekrandan geri yayınlanmaz.
     */
    private Locked lock(long questionId, Integer expectedVersion) {
        if (expectedVersion == null) {
            throw new BadRequestException("Sürüm bilgisi eksik. Sayfayı yenileyip tekrar deneyin.");
        }
        List<Object[]> rows = jdbc.query(
                "SELECT product_id, status, version FROM product_questions WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", questionId),
                (rs, i) -> new Object[]{new Locked(rs.getLong("product_id"), rs.getString("status")), rs.getInt("version")});
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Soru bulunamadı.");
        }
        if ((int) rows.getFirst()[1] != expectedVersion) {
            throw ReviewException.conflict("QUESTION_CHANGED",
                    "Bu soru siz bakarken değiştirildi. Liste yenilendi; lütfen tekrar kontrol edin.");
        }
        return (Locked) rows.getFirst()[0];
    }

    private AdminQuestion adminOne(long questionId) {
        return adminFind(questionId).getFirst();
    }

    private List<AdminQuestion> adminFind(long questionId) {
        return jdbc.query("""
                SELECT q.id, q.product_id, p.name AS product_name, q.user_id, q.asker_name, q.question, q.answer,
                       q.status, q.created_at, q.answered_at, q.version, q.filter_reasons, q.offensive_score,
                       q.offensive_verdict
                  FROM product_questions q JOIN products p ON p.id = q.product_id WHERE q.id = :id""",
                new MapSqlParameterSource("id", questionId),
                (rs, i) -> new AdminQuestion(rs.getLong("id"), rs.getLong("product_id"), rs.getString("product_name"),
                        (Long) rs.getObject("user_id", Long.class), rs.getString("asker_name"),
                        rs.getString("question"), rs.getString("answer"), rs.getString("status"),
                        instant(rs.getObject("created_at", OffsetDateTime.class)),
                        instant(rs.getObject("answered_at", OffsetDateTime.class)), rs.getInt("version"),
                        splitReasons(rs.getString("filter_reasons")), rs.getObject("offensive_score", Float.class),
                        rs.getObject("offensive_verdict", Boolean.class)));
    }

    private void audit(User admin, String action, long questionId, Locked old, String newStatus) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("productId", old.productId());
        details.put("oldStatus", old.status());
        details.put("newStatus", newStatus);
        audit.record(admin.getId(), action, TARGET_TYPE, String.valueOf(questionId), details);
    }

    /** Sorunun kırpılmış metni; 10-500 karakter değilse 400. */
    public static String validateQuestion(String raw) {
        return clean(raw, 10, 500, "Soru en az 10, en çok 500 karakter olmalı.");
    }

    private static String clean(String raw, int min, int max, String message) {
        if (raw != null && !SafeText.isSafe(raw)) {
            throw ReviewException.badRequest("INVALID_TEXT", "Metin geçersiz karakter içeriyor.");
        }
        String text = raw == null ? "" : trim(TextNormalizer.stripInvisible(raw));
        int length = text.codePointCount(0, text.length());
        if (length < min || length > max) {
            throw new BadRequestException(message);
        }
        return text;
    }

    /** Baştaki/sondaki boşluk; NBSP dahil (ReviewInput ile ve tarayıcıdaki trim() ile aynı). */
    private static String trim(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isSpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\uFEFF';
    }

    private static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }

    private static boolean isAdmin(User user) {
        return user != null && user.getRole() == com.sarikaya.e_ticaret.user.entity.Role.ADMIN;
    }
}
