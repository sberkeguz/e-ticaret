package com.sarikaya.e_ticaret.review.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * Ürünün yorum özeti. averageRating tek ondalık (HALF_UP), hiç puan yoksa null. distribution "1".."5"
 * anahtarlı. aiSummary: yapay zekâ özeti var, gizlenmemiş ve yayındaki metinli yorum en az 5 ise dolu; aksi
 * hâlde null. basedOnReviewCount özette kullanılan yorum sayısıdır (en çok 20), generatedAt özetin üretildiği an.
 */
public record ReviewSummaryResponse(
        int ratingCount,
        int textCount,
        BigDecimal averageRating,
        Map<String, Integer> distribution,
        AiSummary aiSummary
) {
    public record AiSummary(String text, int basedOnReviewCount, Instant generatedAt) {
    }
}
