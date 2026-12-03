package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.exception.ApiError;
import com.sarikaya.e_ticaret.review.service.ReviewInput;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException;

import java.time.Instant;

/**
 * Yalnızca yorum controller'ları için (uygulamanın geri kalanı etkilenmez):
 * <ul>
 *   <li>Adres ya da sorgu parametresi tür dönüşümü başarısızsa ("/api/products/abc/reviews", "?star=x")
 *       genel işleyicinin 500'ü yerine 400 INVALID_PARAMETER.</li>
 *   <li>Gövde okunamadıysa ve sorun puan alanındaysa ("5", 4.5, true...) 400 INVALID_RATING ve puan mesajı;
 *       diğer okunamayan gövdeler genel işleyicideki gibi 400 MALFORMED_REQUEST.</li>
 * </ul>
 */
@RestControllerAdvice(basePackages = "com.sarikaya.e_ticaret.review")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ReviewExceptionHandler {

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return badRequest("INVALID_PARAMETER", "İstek parametresi geçersiz.");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadable(HttpMessageNotReadableException e) {
        if (failedOnField(e, "rating")) {
            var rating = ReviewInput.invalidRating();
            return badRequest(rating.getCode(), rating.getMessage());
        }
        return badRequest("MALFORMED_REQUEST", "İstek gövdesi geçersiz.");
    }

    private static boolean failedOnField(Throwable error, String field) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof JacksonException jackson) {
                return jackson.getPath().stream().anyMatch(ref -> field.equals(ref.getPropertyName()));
            }
        }
        return false;
    }

    private static ResponseEntity<ApiError> badRequest(String code, String message) {
        return ResponseEntity.badRequest().body(new ApiError(HttpStatus.BAD_REQUEST.value(), code, message,
                Instant.now()));
    }
}
