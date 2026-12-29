package com.sarikaya.e_ticaret.review.ai;

import java.time.Instant;

/**
 * Komut (backend → review-ai-service): ürün sorusunu küfür ve konu modeline sor. Kişisel veri yok; yalnız soru
 * numarası, metni ve ürünün adı (konu modeli için; soran kişinin adı gönderilmez). Yanıt {@link QuestionCheckEvents}
 * ile okunur.
 */
public record QuestionCheckRequested(String messageId, String type, int version, String occurredAt, Data data) {
    public record Data(long questionId, String text, String productName, String expiresAt) {
    }

    public static QuestionCheckRequested of(String messageId, Instant occurredAt, Data data) {
        return new QuestionCheckRequested(messageId, ReviewAiTopology.QUESTION_CHECK_TYPE, 1,
                ReviewSummaryRequested.time(occurredAt), data);
    }
}
