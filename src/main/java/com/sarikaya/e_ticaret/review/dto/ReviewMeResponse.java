package com.sarikaya.e_ticaret.review.dto;

import java.util.Map;

/**
 * GET /api/products/{id}/reviews/me.
 *
 * @param eligibility CAN_REVIEW, ALREADY_REVIEWED, NOT_PURCHASED, NOT_DELIVERED ya da ADMIN
 * @param review      kullanıcının bu üründeki aktif yorumu ya da null
 * @param nameOptions FULL (ad ya da soyad boşsa null), MASKED, INITIALS önizlemeleri
 */
public record ReviewMeResponse(String eligibility, OwnReview review, Map<String, String> nameOptions) {
}
