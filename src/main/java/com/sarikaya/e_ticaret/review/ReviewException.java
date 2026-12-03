package com.sarikaya.e_ticaret.review;

import com.sarikaya.e_ticaret.exception.ApiException;
import org.springframework.http.HttpStatus;

/**
 * Yorum uçlarının kodlu hataları. Her hata ApiError gövdesiyle ve dolu bir code ile döner; ön yüzün apiFetch'i
 * kodlu 403'te oturumu kapatmaz. Mesajlar kullanıcıya gösterilecek Türkçe metinlerdir.
 */
public class ReviewException extends ApiException {

    public ReviewException(HttpStatus status, String code, String message) {
        super(status, code, message);
    }

    public static ReviewException productNotFound() {
        // Ürün uçlarındaki 404 ile aynı kod ve metin.
        return new ReviewException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Ürün bulunamadı.");
    }

    public static ReviewException reviewNotFound() {
        return new ReviewException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND", "Değerlendirme bulunamadı.");
    }

    public static ReviewException badRequest(String code, String message) {
        return new ReviewException(HttpStatus.BAD_REQUEST, code, message);
    }

    public static ReviewException forbidden(String code, String message) {
        return new ReviewException(HttpStatus.FORBIDDEN, code, message);
    }

    public static ReviewException conflict(String code, String message) {
        return new ReviewException(HttpStatus.CONFLICT, code, message);
    }
}
