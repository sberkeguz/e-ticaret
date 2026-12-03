package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.dto.VoteResponse;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Faydalı oyu. Kişi başı bir oy (review_votes birincil anahtarı); satın alma şartı yok. Yalnızca ürünü
 * mağazada görünen PUBLISHED yorumlara oy verilir/geri alınır, diğerleri 404. Kendi yorumuna 403
 * CANNOT_VOTE_OWN, admin 403 ADMIN_CANNOT_VOTE.
 * <p>
 * Kullanıcı satırı paylaşımlı, sonra yorum satırı kilitlenir (ürün sayıları değişmez); aynı yorumdaki paralel oylar bu kilitle sıraya
 * girer. helpful_count her seferinde review_votes'tan sayılarak yazılır; gizlenen yorumun oyları silinmez,
 * yorum geri alınınca aynı sayı görünür.
 */
@Service
public class ReviewVoteService {
    private final JdbcTemplate jdbc;
    private final ReviewProducts products;

    public ReviewVoteService(JdbcTemplate jdbc, ReviewProducts products) {
        this.jdbc = jdbc;
        this.products = products;
    }

    @Transactional
    public VoteResponse vote(User user, long reviewId, boolean helpful) {
        if (user.getRole() == Role.ADMIN) {
            throw ReviewException.forbidden("ADMIN_CANNOT_VOTE", "Yönetici hesabıyla oy verilemez.");
        }
        // Kullanıcı satırı yorumdan önce kilitlenir (kilit sırası: kullanıcı → yorum; bkz. ReviewUserCleanup).
        if (jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR KEY SHARE", Long.class, user.getId()).isEmpty()) {
            throw ReviewException.reviewNotFound();
        }
        List<long[]> rows = jdbc.query(
                "SELECT user_id, product_id FROM product_reviews WHERE id = ? AND status = 'PUBLISHED' FOR UPDATE",
                (rs, i) -> new long[]{rs.getLong("user_id"), rs.getLong("product_id")}, reviewId);
        if (rows.isEmpty()) {
            throw ReviewException.reviewNotFound();
        }
        products.requireVisible(rows.getFirst()[1], false);
        if (rows.getFirst()[0] == user.getId()) {
            throw ReviewException.forbidden("CANNOT_VOTE_OWN", "Kendi değerlendirmenize oy veremezsiniz.");
        }
        if (helpful) {
            jdbc.update("INSERT INTO review_votes (review_id, user_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                    reviewId, user.getId());
        } else {
            jdbc.update("DELETE FROM review_votes WHERE review_id = ? AND user_id = ?", reviewId, user.getId());
        }
        Integer count = jdbc.queryForObject("""
                UPDATE product_reviews
                   SET helpful_count = (SELECT count(*) FROM review_votes WHERE review_id = ?)
                 WHERE id = ?
                RETURNING helpful_count""", Integer.class, reviewId, reviewId);
        return new VoteResponse(count == null ? 0 : count, helpful);
    }
}
