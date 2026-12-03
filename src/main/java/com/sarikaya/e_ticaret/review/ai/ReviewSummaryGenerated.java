package com.sarikaya.e_ticaret.review.ai;

import java.time.Instant;
import java.util.UUID;

/**
 * Olay (review-ai-service → backend), sözleşme v1: contract/review-summary-generated.v1.schema.json. Gövdenin
 * yalnız backend'in kullandığı alanları; doğrulamayı ReviewAiEvents.parse yapar. summary loglanmaz.
 */
public record ReviewSummaryGenerated(String messageId, Instant occurredAt, String traceId, UUID requestId,
                                     long productId, long sourceContentVersion, String summary,
                                     int basedOnReviewCount, String modelVersion, Instant generatedAt)
        implements ReviewAiEvent {

    @Override
    public String type() {
        return ReviewAiTopology.GENERATED_TYPE;
    }
}
