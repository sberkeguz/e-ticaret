package com.sarikaya.e_ticaret.review.dto;

import java.util.List;
import java.util.Map;

/**
 * GET /api/products/{id}/reviews/me.
 *
 * @param eligibility CAN_REVIEW, ALREADY_REVIEWED, NOT_PURCHASED, NOT_DELIVERED ya da ADMIN
 * @param review      tek yorum kuralında kullanıcının aktif yorumu; sınırsız yorumda (2026-12-11) hep null
 * @param reviews     kullanıcının bu üründeki aktif yorumları, yeni olan önce (düzenleme/silme kartları)
 * @param nameOptions FULL (ad ya da soyad boşsa null), MASKED, INITIALS önizlemeleri
 */
public record ReviewMeResponse(String eligibility, OwnReview review, List<OwnReview> reviews,
                               Map<String, String> nameOptions) {
}
