package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.exception.BadRequestException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Kullanıcı silinmeden önce "Faydalı" oylarını siler ve etkilenen yorumların sayısını yeniden hesaplar.
 * Yorum yazmış kullanıcı (silinmiş yorumu dahil) silinemez: yorumun sahibi kaybolmaz.
 * <p>
 * Kilit sırası oy vermeyle aynıdır: kullanıcı → yorum (id sırasıyla). Kullanıcı satırı kilitliyken
 * ({@link ReviewVoteService#vote} aynı satırı paylaşımlı kilitler) araya yeni oy giremez.
 */
@Service
public class ReviewUserCleanup {
    private final JdbcTemplate jdbc;

    public ReviewUserCleanup(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeUserDelete(long userId) {
        jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, userId);
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM product_reviews WHERE user_id = ?)", Boolean.class, userId))) {
            throw new BadRequestException("Bu kullanıcının değerlendirmeleri olduğu için silinemez.");
        }
        List<Long> reviewIds = jdbc.queryForList("""
                SELECT r.id FROM product_reviews r
                 WHERE r.id IN (SELECT v.review_id FROM review_votes v WHERE v.user_id = ?)
                 ORDER BY r.id
                   FOR UPDATE""", Long.class, userId);
        jdbc.update("DELETE FROM review_votes WHERE user_id = ?", userId);
        for (Long reviewId : reviewIds) {
            jdbc.update("""
                    UPDATE product_reviews
                       SET helpful_count = (SELECT count(*) FROM review_votes WHERE review_id = ?)
                     WHERE id = ?""", reviewId, reviewId);
        }
    }
}
