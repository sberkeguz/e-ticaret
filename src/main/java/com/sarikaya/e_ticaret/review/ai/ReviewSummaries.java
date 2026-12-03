package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.review.dto.ReviewSummaryResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** product_review_summaries okuma; admin gizlemesinde ve sahibinin metnini geri çekmesinde özet kapatma. */
@Component
public class ReviewSummaries {
    /** Özet kutusu ve özet isteği için gereken en az yayındaki metinli yorum sayısı (kriter 56). */
    public static final int MIN_TEXT_REVIEWS = 5;

    private final JdbcTemplate jdbc;
    private final Duration debounce;

    public ReviewSummaries(JdbcTemplate jdbc, @Value("${review-ai.request-debounce:5m}") Duration debounce) {
        this.jdbc = jdbc;
        this.debounce = debounce;
    }

    /**
     * Mağazada gösterilecek özet: kayıt var, gizlenmemiş (suppressed=false) ve yayındaki metinli yorum en az
     * {@link #MIN_TEXT_REVIEWS}. Aksi hâlde boş (kutu gösterilmez).
     */
    public Optional<ReviewSummaryResponse.AiSummary> visible(long productId, int publishedTextReviews) {
        if (publishedTextReviews < MIN_TEXT_REVIEWS) {
            return Optional.empty();
        }
        List<ReviewSummaryResponse.AiSummary> rows = jdbc.query("""
                SELECT summary_text, based_on_review_count, generated_at
                  FROM product_review_summaries
                 WHERE product_id = ? AND NOT suppressed""",
                (rs, i) -> new ReviewSummaryResponse.AiSummary(rs.getString("summary_text"),
                        rs.getInt("based_on_review_count"), rs.getTimestamp("generated_at").toInstant()),
                productId);
        return rows.stream().findFirst();
    }

    /**
     * Admin bir yorumu gizledi (çağıran ürün kilidini tutuyor ve sayıları yeniden hesapladı). Yorumun metni ya bu
     * gizlemeyle ya da daha önce (kullanıcı metni sildiyse) içerikten çıktı; her ikisi de içerik sürümünü
     * artırdığı için güncel sürümün özeti o metni içeremez, daha eski sürümlerinki içerebilir. Bu yüzden eski
     * sürümlü özet gizlenir ve artık kabul edilmez (summary_min_version); güncel sürümlü özet açık kalır (kapatılsa
     * aynı sürüm yeniden istenmez, kutu kalıcı kapanırdı). Güncel sürüm henüz istenmediyse istek bekleme süresi
     * beklenmeden gider (summary_urgent).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void suppressAfterHide(long productId) {
        closeOlderVersions(productId);
        jdbc.update("""
                UPDATE product_review_stats
                   SET summary_urgent = summary_urgent OR content_version > summary_requested_version
                 WHERE product_id = ?""", productId);
    }

    /**
     * Sahibi yayındaki metnini geri çekti (sildi, metni kaldırdı ya da düzenlemesi incelemeye düştü). Kapatma
     * {@link #suppressAfterHide} ile aynıdır. Acil işaret yalnızca son istekten (yayını süren istek
     * dahil) bu yana bekleme süresi (5 dk) geçtiyse konur; yoksa istek normal beklemeyle gider. Böylece tekrarlanan kullanıcı işlemleri ürün başına 5
     * dakikada birden fazla istek üretemez (admin gizlemesi bu sınıra girmez).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void suppressAfterWithdrawal(long productId) {
        closeOlderVersions(productId);
        jdbc.update("""
                UPDATE product_review_stats
                   SET summary_urgent = summary_urgent
                       OR (content_version > summary_requested_version
                           AND greatest(summary_requested_at, summary_pending_at, '-infinity')
                               <= now() - make_interval(secs => ?))
                 WHERE product_id = ?""", debounce.toSeconds(), productId);
    }

    private void closeOlderVersions(long productId) {
        jdbc.update("""
                UPDATE product_review_summaries m
                   SET suppressed = true
                  FROM product_review_stats s
                 WHERE m.product_id = ? AND s.product_id = m.product_id
                   AND m.source_content_version < s.content_version""", productId);
        jdbc.update("""
                UPDATE product_review_stats
                   SET summary_min_version = content_version
                 WHERE product_id = ?""", productId);
    }
}
