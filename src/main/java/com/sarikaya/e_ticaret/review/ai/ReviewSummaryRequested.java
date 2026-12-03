package com.sarikaya.e_ticaret.review.ai;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Komut (backend → review-ai-service), sözleşme v1: contract/review-summary-requested.v1.schema.json.
 * Alanlar şemadaki sırayla; şemada olmayan alan yoktur (şema additionalProperties: false). Kişisel veri yok:
 * yorum yazarının adı, kullanıcı id'si ya da e-postası bu kayıtta hiç bulunmaz. traceId isteğe bağlı olduğu için
 * gönderilmez. Zamanlar ISO-8601 UTC ("Z") metnidir.
 */
public record ReviewSummaryRequested(String messageId, String type, int version, String occurredAt, Data data) {

    public record Data(long productId, String productName, String language, long contentVersion, String expiresAt,
                       int maxSummaryChars, int totalPublishedTextReviews, BigDecimal averageRating,
                       Map<String, Integer> ratingDistribution, List<Review> reviews) {
    }

    /** Yalnızca yayındaki metinli yorum; yazar bilgisi yok. */
    public record Review(long reviewId, int rating, String text, String createdAt, boolean edited, int helpfulCount,
                         boolean verifiedPurchase) {
    }

    public static ReviewSummaryRequested of(String messageId, Instant occurredAt, Data data) {
        return new ReviewSummaryRequested(messageId, ReviewAiTopology.REQUESTED_TYPE, 1, time(occurredAt), data);
    }

    /** ISO-8601 UTC, "Z" ile biter (ör. 2026-12-01T10:15:30.123Z). */
    public static String time(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }
}
