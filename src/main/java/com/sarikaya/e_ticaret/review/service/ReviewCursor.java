package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.review.ReviewException;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;

/**
 * Sayfalama imleci: son görülen satırın sıralama türü, anahtarı (puan ya da oy sayısı; NEWEST'te 0),
 * created_at (mikrosaniye) ve id'si. URL'de güvenli base64 olarak taşınır. Başka sıralamanın imleci ya da
 * bozuk ya da aralık dışı değer taşıyan imleç 400 INVALID_CURSOR. İmleçte kullanıcı bilgisi yoktur.
 */
record ReviewCursor(ReviewSort sort, int key, Instant createdAt, long id) {
    /**
     * Uydurulmuş imlecin değerleri veritabanına gitmeden reddedilir (aksi halde PostgreSQL aralığı dışındaki
     * zaman 500 verir). Yorumların created_at'ı bu aralığın dışında olamaz.
     */
    static final Instant MIN_CREATED_AT = Instant.parse("2000-01-01T00:00:00Z");
    static final Instant MAX_CREATED_AT = Instant.parse("9999-12-31T23:59:59Z");

    String encode() {
        long micros = ChronoUnit.MICROS.between(Instant.EPOCH, createdAt);
        String raw = "v1|" + sort.name() + "|" + key + "|" + micros + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
    }

    static ReviewCursor decode(String value, ReviewSort expected) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.US_ASCII);
            String[] parts = raw.split("\\|");
            if (parts.length != 5 || !"v1".equals(parts[0]) || !expected.name().equals(parts[1])) {
                throw invalid();
            }
            Instant createdAt = Instant.EPOCH.plus(Long.parseLong(parts[3]), ChronoUnit.MICROS);
            int key = Integer.parseInt(parts[2]);
            long id = Long.parseLong(parts[4]);
            if (createdAt.isBefore(MIN_CREATED_AT) || createdAt.isAfter(MAX_CREATED_AT) || id <= 0
                    || !expected.isValidKey(key)) {
                throw invalid();
            }
            return new ReviewCursor(expected, key, createdAt, id);
        } catch (IllegalArgumentException | ArithmeticException | DateTimeException e) {
            throw invalid();
        }
    }

    private static ReviewException invalid() {
        return ReviewException.badRequest("INVALID_CURSOR", "Sayfa bilgisi geçersiz, lütfen listeyi yenileyin.");
    }
}
