package com.sarikaya.e_ticaret.review.ai;

import java.time.Instant;

/**
 * Komut (backend → review-ai-service): ürün adından tür tahmini (adım 15). Kişisel veri yok; yalnız ürün id'si ve
 * adı. Yanıt {@link ProductTypeEvents} ile okunur; ad bu arada değiştiyse yok sayılır.
 */
public record ProductTypeRequested(String messageId, String type, int version, String occurredAt, Data data) {
    public record Data(long productId, String name, String expiresAt) {
    }

    public static ProductTypeRequested of(String messageId, Instant occurredAt, Data data) {
        return new ProductTypeRequested(messageId, ReviewAiTopology.PRODUCT_TYPE_REQUESTED_TYPE, 1,
                ReviewSummaryRequested.time(occurredAt), data);
    }
}
