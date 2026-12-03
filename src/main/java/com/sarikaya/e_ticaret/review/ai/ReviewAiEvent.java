package com.sarikaya.e_ticaret.review.ai;

import java.util.UUID;

/** review-ai-service'ten gelen, doğrulanmış olay (ReviewAiEvents.parse üretir). */
public sealed interface ReviewAiEvent permits ReviewSummaryGenerated, ReviewSummaryFailed {
    String messageId();

    String type();

    UUID requestId();

    long productId();

    long sourceContentVersion();
}
