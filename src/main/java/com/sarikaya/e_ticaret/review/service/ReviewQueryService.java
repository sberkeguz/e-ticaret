package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.ai.ReviewSummaries;
import com.sarikaya.e_ticaret.review.dto.ReviewPage;
import com.sarikaya.e_ticaret.review.dto.ReviewSummaryResponse;
import com.sarikaya.e_ticaret.review.dto.StoreReview;
import com.sarikaya.e_ticaret.review.entity.ProductReviewStats;
import com.sarikaya.e_ticaret.review.repository.ProductReviewStatsRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mağaza okuma uçları (misafir dahil). Yalnızca PUBLISHED yorumlar görünür; listede ayrıca yalnızca metinli
 * olanlar. Yorum satırlarına ve siparişlere yalnızca okuma yapılır.
 */
@Service
public class ReviewQueryService {
    public static final int DEFAULT_PAGE_SIZE = 10;
    public static final int MAX_PAGE_SIZE = 50;

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductReviewStatsRepository statsRepository;
    private final ReviewProducts products;
    private final ReviewSummaries aiSummaries;
    private final ProductTypes productTypes;

    public ReviewQueryService(NamedParameterJdbcTemplate jdbc, ProductReviewStatsRepository statsRepository,
                              ReviewProducts products, ReviewSummaries aiSummaries, ProductTypes productTypes) {
        this.jdbc = jdbc;
        this.statsRepository = statsRepository;
        this.products = products;
        this.aiSummaries = aiSummaries;
        this.productTypes = productTypes;
    }

    @Transactional(readOnly = true)
    public ReviewSummaryResponse summary(long productId, boolean admin) {
        products.requireVisible(productId, admin);
        ProductReviewStats stats = statsRepository.findById(productId).orElse(null);
        Map<String, Integer> distribution = new LinkedHashMap<>();
        if (stats == null) {
            for (int star = 1; star <= 5; star++) {
                distribution.put(String.valueOf(star), 0);
            }
            return new ReviewSummaryResponse(0, 0, null, distribution, null);
        }
        distribution.put("1", stats.getCount1());
        distribution.put("2", stats.getCount2());
        distribution.put("3", stats.getCount3());
        distribution.put("4", stats.getCount4());
        distribution.put("5", stats.getCount5());
        // Yapay zekâ özeti: var, gizlenmemiş ve yayındaki metinli yorum en az 5 ise; yoksa null.
        return new ReviewSummaryResponse(stats.getRatingCount(), stats.getTextCount(),
                average(stats.getRatingSum(), stats.getRatingCount()), distribution,
                aiSummaries.visible(productId, stats.getTextCount()).orElse(null));
    }

    /** Tek ondalık, HALF_UP; hiç puan yoksa null. */
    public static BigDecimal average(long ratingSum, int ratingCount) {
        if (ratingCount == 0) {
            return null;
        }
        return BigDecimal.valueOf(ratingSum).divide(BigDecimal.valueOf(ratingCount), 1, RoundingMode.HALF_UP);
    }

    /**
     * @param viewerId giriş yapmış kullanıcının id'si ya da misafir için null (mine/votedByMe false olur)
     * @param star     yalnızca bu puan (1..5) ya da null
     */
    @Transactional(readOnly = true)
    public ReviewPage list(long productId, boolean admin, Long viewerId, String sortParam, Integer star,
                           String cursorParam, Integer sizeParam) {
        return list(productId, admin, viewerId, sortParam, star, null, cursorParam, sizeParam);
    }

    /** @param topic yalnızca bu konudaki yorumlar (açık konu id'si) ya da null. Kapalı/önerilen konu boş liste verir. */
    @Transactional(readOnly = true)
    public ReviewPage list(long productId, boolean admin, Long viewerId, String sortParam, Integer star, Long topic,
                           String cursorParam, Integer sizeParam) {
        products.requireVisible(productId, admin);
        ReviewSort sort = ReviewSort.parse(sortParam);
        if (star != null && (star < 1 || star > 5)) {
            throw ReviewException.badRequest("INVALID_PARAMETER", "Yıldız süzgeci 1 ile 5 arasında olmalıdır.");
        }
        int size = Math.clamp(sizeParam == null ? DEFAULT_PAGE_SIZE : sizeParam, 1, MAX_PAGE_SIZE);
        ReviewCursor cursor = cursorParam == null || cursorParam.isBlank() ? null : ReviewCursor.decode(cursorParam, sort);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("productId", productId)
                .addValue("viewerId", viewerId == null ? -1L : viewerId)
                .addValue("limit", size + 1);
        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.user_id, r.rating, r.body, r.display_name, r.created_at, r.edited_at,
                       r.helpful_count,
                       %s AS verified_purchase,
                       EXISTS (SELECT 1 FROM review_votes v WHERE v.review_id = r.id AND v.user_id = :viewerId)
                           AS voted_by_me
                  FROM product_reviews r
                 WHERE r.product_id = :productId
                   AND r.status = 'PUBLISHED'
                   AND r.body IS NOT NULL
                """.formatted(ReviewEligibility.verifiedPurchaseSql("r.user_id", "r.product_id")));
        if (star != null) {
            sql.append(" AND r.rating = :star");
            params.addValue("star", star);
        }
        if (topic != null) {
            sql.append("""
                     AND EXISTS (SELECT 1 FROM product_review_topics pt
                                   JOIN review_topics t ON t.id = pt.topic_id
                                  WHERE pt.review_id = r.id AND pt.topic_id = :topic AND t.status = 'ACTIVE')""");
            params.addValue("topic", topic);
        }
        if (cursor != null) {
            sql.append(" AND ").append(sort.after());
            params.addValue("key", cursor.key())
                    .addValue("createdAt", Timestamp.from(cursor.createdAt()))
                    .addValue("id", cursor.id());
        }
        sql.append(" ORDER BY ").append(sort.orderBy()).append(" LIMIT :limit");

        List<Row> rows = jdbc.query(sql.toString(), params, (rs, i) -> new Row(
                rs.getLong("id"), rs.getLong("user_id"), rs.getInt("rating"), rs.getString("body"),
                rs.getString("display_name"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("edited_at") != null, rs.getInt("helpful_count"),
                rs.getBoolean("verified_purchase"), rs.getBoolean("voted_by_me")));

        boolean more = rows.size() > size;
        List<Row> pageRows = more ? rows.subList(0, size) : rows;
        List<StoreReview> items = new ArrayList<>(pageRows.size());
        for (Row row : pageRows) {
            items.add(new StoreReview(row.id, row.rating, row.body, row.displayName, row.createdAt, row.edited,
                    row.verifiedPurchase, row.helpfulCount, row.votedByMe,
                    viewerId != null && viewerId == row.userId));
        }
        String next = null;
        if (more) {
            Row last = pageRows.getLast();
            int key = switch (sort) {
                case NEWEST -> 0;
                case HIGHEST, LOWEST -> last.rating;
                case HELPFUL -> last.helpfulCount;
            };
            next = new ReviewCursor(sort, key, last.createdAt, last.id).encode();
        }
        return new ReviewPage(items, next);
    }

    /** Ürünün yayındaki metinli yorumlarında geçen açık konular, çoktan aza (mağaza süzgeci). */
    @Transactional(readOnly = true)
    public List<ReviewTopicCount> topics(long productId, boolean admin) {
        products.requireVisible(productId, admin);
        // Ürünün türüne uymayan konu (ör. telefonda "Lezzet") süzgeçte gösterilmez; yorumun kendisi yerinde kalır.
        java.util.Set<String> types = productTypes.ofProduct(productId);
        return jdbc.query("""
                SELECT t.id, t.name, t.product_types, count(*) AS review_count
                  FROM product_review_topics pt
                  JOIN review_topics t ON t.id = pt.topic_id AND t.status = 'ACTIVE'
                  JOIN product_reviews r ON r.id = pt.review_id
                 WHERE r.product_id = :productId AND r.status = 'PUBLISHED' AND r.body IS NOT NULL
                 GROUP BY t.id, t.name, t.product_types
                 ORDER BY review_count DESC, t.name""", new MapSqlParameterSource("productId", productId),
                (rs, i) -> ProductTypes.fits(types, rs.getString("product_types"))
                        ? new ReviewTopicCount(rs.getLong("id"), rs.getString("name"), rs.getInt("review_count")) : null)
                .stream().filter(java.util.Objects::nonNull).toList();
    }

    public record ReviewTopicCount(long id, String name, int count) {
    }

    private record Row(long id, long userId, int rating, String body, String displayName, Instant createdAt,
                       boolean edited, int helpfulCount, boolean verifiedPurchase, boolean votedByMe) {
    }
}
