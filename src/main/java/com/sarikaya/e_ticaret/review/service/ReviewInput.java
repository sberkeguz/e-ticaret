package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.dto.ReviewRequest;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.filter.TextNormalizer;
import com.sarikaya.e_ticaret.shipment.messaging.SafeText;

/**
 * Denetlenmiş ve temizlenmiş yorum girdisi. Sıra:
 * <ol>
 *   <li>Puan 1..5 değilse (yoksa) 400 INVALID_RATING.</li>
 *   <li>Görünen isim FULL, MASKED ya da INITIALS değilse 400 INVALID_NAME_DISPLAY.</li>
 *   <li>Metinde kontrol karakteri (NUL vb.) ya da geçersiz karakter varsa 400 INVALID_TEXT.</li>
 *   <li>Görünmez karakterler atılır, baş/son boşluklar (NBSP dahil) kırpılır; geriye bir şey kalmazsa metin
 *       yok (null) sayılır.</li>
 *   <li>Kalan metin 10..2000 karakter (Unicode kod noktası, veritabanındaki char_length ile aynı) değilse
 *       400 INVALID_TEXT.</li>
 * </ol>
 * İçerik filtresi bu denetimlerden sonra, servis içinde çalışır.
 *
 * @param text temizlenmiş metin ya da null
 */
public record ReviewInput(int rating, String text, NameDisplay nameDisplay) {
    public static final int MIN_TEXT = 10;
    public static final int MAX_TEXT = 2000;

    public static ReviewInput of(ReviewRequest request) {
        if (request == null || request.rating() == null || request.rating() < 1 || request.rating() > 5) {
            throw invalidRating();
        }
        NameDisplay mode = request.nameDisplay();
        if (mode == null || mode == NameDisplay.ANON) {
            throw ReviewException.badRequest("INVALID_NAME_DISPLAY", "Görünen isim seçeneği geçersiz.");
        }
        return new ReviewInput(request.rating(), cleanText(request.text()), mode);
    }

    public static ReviewException invalidRating() {
        return ReviewException.badRequest("INVALID_RATING", "Lütfen 1 ile 5 arasında puan verin.");
    }

    static String cleanText(String raw) {
        if (raw == null) {
            return null;
        }
        if (!SafeText.isSafe(raw)) {
            throw ReviewException.badRequest("INVALID_TEXT", "Değerlendirme metni geçersiz karakter içeriyor.");
        }
        String text = trim(TextNormalizer.stripInvisible(raw));
        if (text.isEmpty()) {
            return null;
        }
        int length = text.codePointCount(0, text.length());
        if (length < MIN_TEXT || length > MAX_TEXT) {
            throw ReviewException.badRequest("INVALID_TEXT",
                    "Değerlendirme metni " + MIN_TEXT + " ile " + MAX_TEXT + " karakter arasında olmalıdır.");
        }
        return text;
    }

    /** Baştaki ve sondaki boşlukları atar; String.strip'ten farklı olarak bölünmez boşluğu (NBSP) da sayar. */
    private static String trim(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isSpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
