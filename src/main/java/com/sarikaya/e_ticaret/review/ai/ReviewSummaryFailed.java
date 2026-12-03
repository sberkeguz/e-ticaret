package com.sarikaya.e_ticaret.review.ai;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * Olay (review-ai-service → backend), sözleşme v1: contract/review-summary-failed.v1.schema.json. Serbest metinli
 * hata alanı yoktur; yalnız sabit hata kodu. modelVersion model yüklenemediyse null.
 */
public record ReviewSummaryFailed(String messageId, Instant occurredAt, String traceId, UUID requestId,
                                  long productId, long sourceContentVersion, String errorCode, boolean retryable,
                                  String modelVersion) implements ReviewAiEvent {

    public static final Set<String> ERROR_CODES =
            Set.of("INVALID_REQUEST", "MODEL_UNAVAILABLE", "UNSUPPORTED_LANGUAGE", "INTERNAL");

    @Override
    public String type() {
        return ReviewAiTopology.FAILED_TYPE;
    }
}
