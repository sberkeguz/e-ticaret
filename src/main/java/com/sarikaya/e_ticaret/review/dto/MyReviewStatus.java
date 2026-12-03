package com.sarikaya.e_ticaret.review.dto;

/** GET /api/reviews/mine satırı: Siparişlerim ekranındaki "Değerlendir / Değerlendirmeni gör" bağlantıları için. */
public record MyReviewStatus(long productId, long reviewId, String status) {
}
