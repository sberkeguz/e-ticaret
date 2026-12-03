package com.sarikaya.e_ticaret.review.ai;

/**
 * Yorum yapay zekâsı olayı işlenemedi: retryable ise tekrar denenir, değilse DLQ'ya gider. Mesaj yalnız alan adı
 * ve kimlik içerir; özet metni ya da gelen değer yazılmaz.
 */
public class ReviewAiEventException extends RuntimeException {
    private final boolean retryable;

    private ReviewAiEventException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    public static ReviewAiEventException deadLetter(String message) {
        return new ReviewAiEventException(message, false);
    }

    /** Geçici hata (ör. veritabanı): bekleme kuyruklarıyla tekrar denenir. */
    public static ReviewAiEventException retry(String message) {
        return new ReviewAiEventException(message, true);
    }

    public boolean retryable() {
        return retryable;
    }
}
