package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.audit.service.AdminAudit;
import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.ai.ReviewSummaries;
import com.sarikaya.e_ticaret.review.dto.admin.AdminReviewItem;
import com.sarikaya.e_ticaret.review.dto.admin.AdminReviewPage;
import com.sarikaya.e_ticaret.review.dto.admin.AdminReviewUser;
import com.sarikaya.e_ticaret.review.entity.ProductReview;
import com.sarikaya.e_ticaret.review.entity.RejectReason;
import com.sarikaya.e_ticaret.review.entity.ReviewStatus;
import com.sarikaya.e_ticaret.review.repository.ProductReviewRepository;
import com.sarikaya.e_ticaret.shipment.messaging.SafeText;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Admin yorum moderasyonu. Geçişler:
 * <ul>
 *   <li>hide: PUBLISHED → HIDDEN (not zorunlu)</li>
 *   <li>restore: HIDDEN → PUBLISHED</li>
 *   <li>publish: IN_REVIEW ya da REJECTED → PUBLISHED (reddedilen yorumu da yayına alır, ret sebepleri temizlenir;
 *       sahip isteği 2026-12-09)</li>
 *   <li>reject: IN_REVIEW → REJECTED (en az bir sebep zorunlu; birden fazla seçilebilir)</li>
 * </ul>
 * Başka durumdan geçiş 409 INVALID_TRANSITION. Her geçiş kilit sırasını izler (ürün sayıları → yorum), sayıları
 * aynı transaction'da yeniden hesaplar ve AdminAudit kaydını aynı transaction'da yazar; biri başarısız olursa
 * hiçbiri kalmaz. Audit ayrıntısında eski/yeni durum, ürün ve (reddetmede) sebep kodu vardır; yorum metni ve
 * gizleme notu yoktur.
 */
@Service
public class ReviewModeration {
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_NOTE = 500;
    /** Tarih süzgeci mağazanın saat dilimindeki gün sınırlarıyla yorumlanır. */
    static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");
    static final String TARGET_TYPE = "PRODUCT_REVIEW";
    static final int MIN_YEAR = 1;
    static final int MAX_YEAR = 9999;

    private final ProductReviewRepository reviews;
    private final ReviewStatsService stats;
    private final AdminAudit audit;
    private final NamedParameterJdbcTemplate jdbc;
    private final ReviewSummaries aiSummaries;

    public ReviewModeration(ProductReviewRepository reviews, ReviewStatsService stats, AdminAudit audit,
                            NamedParameterJdbcTemplate jdbc, ReviewSummaries aiSummaries) {
        this.reviews = reviews;
        this.stats = stats;
        this.audit = audit;
        this.jdbc = jdbc;
        this.aiSummaries = aiSummaries;
    }

    /**
     * Süzgeçlerin hepsi isteğe bağlıdır. status verilmezse DELETED dışındaki tüm yorumlar gelir. from/to
     * yyyy-MM-dd, ikisi de dahil. Geçersiz değer 400 INVALID_PARAMETER.
     */
    @Transactional(readOnly = true)
    public AdminReviewPage list(String status, Long productId, Integer rating, String from, String to,
                                Integer pageParam, Integer sizeParam) {
        int page = pageParam == null ? 0 : pageParam;
        if (page < 0) {
            throw invalidParameter("Sayfa numarası 0 ya da daha büyük olmalıdır.");
        }
        int size = Math.clamp(sizeParam == null ? DEFAULT_PAGE_SIZE : sizeParam, 1, MAX_PAGE_SIZE);
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        if (status == null || status.isBlank()) {
            where.append(" AND r.status <> 'DELETED'");
        } else {
            where.append(" AND r.status = :status");
            params.addValue("status", parseStatus(status).name());
        }
        if (productId != null) {
            where.append(" AND r.product_id = :productId");
            params.addValue("productId", productId);
        }
        if (rating != null) {
            if (rating < 1 || rating > 5) {
                throw invalidParameter("Puan süzgeci 1 ile 5 arasında olmalıdır.");
            }
            where.append(" AND r.rating = :rating");
            params.addValue("rating", rating);
        }
        if (from != null && !from.isBlank()) {
            where.append(" AND r.created_at >= :from");
            params.addValue("from", Timestamp.from(dayStart(from, 0)));
        }
        if (to != null && !to.isBlank()) {
            where.append(" AND r.created_at < :to");
            params.addValue("to", Timestamp.from(dayStart(to, 1)));
        }
        Long total = jdbc.queryForObject("SELECT count(*) FROM product_reviews r" + where, params, Long.class);
        long totalItems = total == null ? 0 : total;
        params.addValue("limit", size).addValue("offset", (long) page * size);
        List<AdminReviewItem> items = jdbc.query(SELECT + where + " ORDER BY r.created_at DESC, r.id DESC"
                + " LIMIT :limit OFFSET :offset", params, ReviewModeration::item);
        return new AdminReviewPage(items, page, size, totalItems, (int) ((totalItems + size - 1) / size));
    }

    @Transactional(readOnly = true)
    public long pendingCount() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM product_reviews WHERE status = 'IN_REVIEW'",
                new MapSqlParameterSource(), Long.class);
        return count == null ? 0 : count;
    }

    /**
     * Gizlenen yorumun (bugünkü ya da kullanıcının sonradan sildiği) metni yapay zekâ özetine girmiş olabilir:
     * aynı transaction'da güncel içerikten eski özetler kapatılır ({@link ReviewSummaries#suppressAfterHide}).
     */
    @Transactional
    public AdminReviewItem hide(User admin, long reviewId, String rawNote) {
        String note = cleanNote(rawNote);
        AdminReviewItem item = transition(admin, reviewId, null, Set.of(ReviewStatus.PUBLISHED), ReviewStatus.HIDDEN,
                "REVIEW_HIDE", null, review -> review.setHideNote(note));
        aiSummaries.suppressAfterHide(item.productId());
        return item;
    }

    @Transactional
    public AdminReviewItem restore(User admin, long reviewId) {
        return transition(admin, reviewId, null, Set.of(ReviewStatus.HIDDEN), ReviewStatus.PUBLISHED, "REVIEW_RESTORE", null,
                review -> { });
    }

    @Transactional
    public AdminReviewItem publish(User admin, long reviewId, Instant expectedUpdatedAt) {
        requireVersion(expectedUpdatedAt);
        return transition(admin, reviewId, expectedUpdatedAt, Set.of(ReviewStatus.IN_REVIEW, ReviewStatus.REJECTED),
                ReviewStatus.PUBLISHED, "REVIEW_PUBLISH", null,
                review -> {
                    review.setPublishedAt(Instant.now());
                    review.setRejectReasonsFrom(null);
                });
    }

    @Transactional
    public AdminReviewItem reject(User admin, long reviewId, RejectReason reason, Instant expectedUpdatedAt) {
        return reject(admin, reviewId, reason, null, expectedUpdatedAt);
    }

    /** reason (eski tek alan) ve reasons birleştirilir; tekrarlar atılır, enum sırasına konur. */
    @Transactional
    public AdminReviewItem reject(User admin, long reviewId, RejectReason reason, List<RejectReason> reasons,
                                  Instant expectedUpdatedAt) {
        java.util.EnumSet<RejectReason> all = java.util.EnumSet.noneOf(RejectReason.class);
        if (reason != null) {
            all.add(reason);
        }
        if (reasons != null) {
            reasons.stream().filter(java.util.Objects::nonNull).forEach(all::add);
        }
        if (all.isEmpty()) {
            throw ReviewException.badRequest("INVALID_REJECT_REASON", "Lütfen bir reddetme sebebi seçin.");
        }
        requireVersion(expectedUpdatedAt);
        String codes = all.stream().map(Enum::name).collect(java.util.stream.Collectors.joining(","));
        return transition(admin, reviewId, expectedUpdatedAt, Set.of(ReviewStatus.IN_REVIEW), ReviewStatus.REJECTED,
                "REVIEW_REJECT", codes, review -> review.setRejectReasonsFrom(all));
    }

    private static void requireVersion(Instant expectedUpdatedAt) {
        if (expectedUpdatedAt == null) {
            throw invalidParameter("Değerlendirmenin sürümü eksik; sayfayı yenileyip tekrar deneyin.");
        }
    }

    /**
     * @param seen admin'in gördüğü sürümün updatedAt değeri; sahibi o andan sonra düzenlediyse 409 (görülmeyen metin
     *             onaylanmaz). Gizleme ve geri almada null: gizleme koruyucudur (sahibi art arda düzenleyerek
     *             kaçamasın), gizli yorumu da sahibi düzenleyemez.
     */
    private AdminReviewItem transition(User admin, long reviewId, Instant seen, Set<ReviewStatus> allowed, ReviewStatus to,
                                       String action, String reasons, java.util.function.Consumer<ProductReview> change) {
        // Kilitten önce yalnızca ürün id'si okunur (varlık oturuma yüklenmez); durum kilitten sonra taze okunur.
        long productId = reviews.findKeysById(reviewId).orElseThrow(ReviewException::reviewNotFound).getProductId();
        stats.lockStats(productId);
        ProductReview review = reviews.findByIdForUpdate(reviewId).orElseThrow(ReviewException::reviewNotFound);
        ReviewStatus from = review.getStatus();
        if (!allowed.contains(from) || (seen != null && !seen.equals(review.getUpdatedAt()))) {
            throw ReviewException.conflict("INVALID_TRANSITION",
                    "Bu değerlendirme değişmiş; sayfayı yenileyip tekrar deneyin.");
        }
        Instant now = Instant.now();
        change.accept(review);
        review.setStatus(to);
        review.setModeratedAt(now);
        review.setModeratedBy(admin.getId());
        review.setUpdatedAt(now);
        stats.recompute(review.getProductId());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("from", from.name());
        details.put("to", to.name());
        details.put("productId", review.getProductId());
        if (reasons != null) {
            details.put("reason", reasons.split(",")[0]);
            details.put("reasons", reasons);
        }
        audit.record(admin.getId(), action, TARGET_TYPE, String.valueOf(reviewId), details);
        return jdbc.queryForObject(SELECT + " WHERE r.id = :id", new MapSqlParameterSource("id", reviewId),
                ReviewModeration::item);
    }

    static String cleanNote(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ReviewException.badRequest("INVALID_NOTE", "Gizleme notu zorunludur.");
        }
        if (!SafeText.isSafe(raw)) {
            throw ReviewException.badRequest("INVALID_NOTE", "Gizleme notu geçersiz karakter içeriyor.");
        }
        String note = raw.strip();
        if (note.codePointCount(0, note.length()) > MAX_NOTE) {
            throw ReviewException.badRequest("INVALID_NOTE", "Gizleme notu en çok " + MAX_NOTE + " karakter olabilir.");
        }
        return note;
    }

    private static ReviewStatus parseStatus(String value) {
        try {
            return ReviewStatus.valueOf(value.strip());
        } catch (IllegalArgumentException e) {
            throw invalidParameter("Durum süzgeci geçersiz.");
        }
    }

    /**
     * yyyy-MM-dd gününün (plusDays gün sonrasının) mağaza saatindeki başlangıcı. Yıl 1..9999 dışındaysa ya da
     * biçim bozuksa 400 INVALID_PARAMETER; böylece veritabanı aralığını aşan tarih 500'e dönüşmez.
     */
    static Instant dayStart(String value, int plusDays) {
        try {
            LocalDate date = LocalDate.parse(value.strip());
            if (date.getYear() < MIN_YEAR || date.getYear() > MAX_YEAR) {
                throw invalidParameter("Tarih süzgeci " + MIN_YEAR + " ile " + MAX_YEAR + " yılları arasında olmalıdır.");
            }
            return date.plusDays(plusDays).atStartOfDay(ZONE).toInstant();
        } catch (DateTimeException | ArithmeticException e) {
            throw invalidParameter("Tarih süzgeci YYYY-AA-GG biçiminde olmalıdır.");
        }
    }

    private static ReviewException invalidParameter(String message) {
        return ReviewException.badRequest("INVALID_PARAMETER", message);
    }

    private static final String SELECT = """
            SELECT r.id, r.product_id, p.name AS product_name, r.rating, r.body, r.display_name,
                   r.display_name_mode, r.status, r.filter_reasons, r.reject_reason, r.reject_reasons, r.hide_note, r.helpful_count,
                   r.created_at, r.edited_at, r.moderated_at, r.updated_at,
                   %s AS purchase_valid,
                   u.id AS user_id, u.username, u.first_name, u.last_name, u.email
              FROM product_reviews r
              JOIN products p ON p.id = r.product_id
              JOIN users u ON u.id = r.user_id
            """.formatted(ReviewEligibility.verifiedPurchaseSql("r.user_id", "r.product_id"));

    private static AdminReviewItem item(ResultSet rs, int rowNum) throws SQLException {
        String reasons = rs.getString("filter_reasons");
        return new AdminReviewItem(rs.getLong("id"), rs.getLong("product_id"), rs.getString("product_name"),
                rs.getInt("rating"), rs.getString("body"), rs.getString("display_name"),
                rs.getString("display_name_mode"), rs.getString("status"),
                reasons == null || reasons.isBlank() ? List.of() : Arrays.asList(reasons.split(",")),
                rs.getString("reject_reason"), codes(rs.getString("reject_reasons"), rs.getString("reject_reason")),
                rs.getString("hide_note"), rs.getInt("helpful_count"),
                instant(rs, "created_at"), instant(rs, "edited_at"), instant(rs, "moderated_at"), instant(rs, "updated_at"),
                rs.getBoolean("purchase_valid"),
                new AdminReviewUser(rs.getLong("user_id"), rs.getString("username"), rs.getString("first_name"),
                        rs.getString("last_name"), rs.getString("email")));
    }

    /** Virgüllü kod listesi; boşsa eski tek alan (V40 öncesi kayıt), o da yoksa boş liste. */
    private static List<String> codes(String csv, String single) {
        if (csv != null && !csv.isBlank()) {
            return Arrays.asList(csv.split(","));
        }
        return single == null ? List.of() : List.of(single);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
