package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.review.ReviewException;

import java.util.Locale;

/**
 * Mağaza listesinin sıralamaları. Her sıralamada eşitlikte yeni olan önce gelir: (created_at, id) azalan.
 * HELPFUL, yapay zekâ özetinde "önerilen" sıralama olarak da kullanılacaktır (en faydalı, eşitlikte en yeni).
 * <p>
 * Sayfalama anahtar kümesiyle (keyset) yapılır: sonraki sayfa, son görülen satırın (anahtar, created_at, id)
 * değerinden sonrasıdır. Sayfalar arasında yeni yorum eklenmesi tekrar ya da atlamaya yol açmaz.
 * <p>
 * Bilinen sınır (kabul edildi): sıralama anahtarı sayfalar arasında değişen yorum tekrar görünebilir ya da hiç
 * görünmeyebilir. HIGHEST/LOWEST'te yorum sahibi puanı düzenlerse, HELPFUL'da oy sayısı değişirse yorum,
 * okunmuş sayfaların bölgesine taşınabilir ve o gezintide atlanır; ters yöne taşınırsa ikinci kez gelir. Ön yüz
 * tekrarları id ile ayıklar; atlanan yorum liste yenilenince görünür. NEWEST'te anahtar (created_at, id)
 * değişmediği için bu durum olmaz.
 */
public enum ReviewSort {
    NEWEST(null, null),
    HIGHEST("r.rating", "DESC"),
    LOWEST("r.rating", "ASC"),
    HELPFUL("r.helpful_count", "DESC");

    /** Birincil anahtar sütunu; NEWEST'te yok (yalnızca created_at, id). */
    final String keyColumn;
    final String keyDirection;

    ReviewSort(String keyColumn, String keyDirection) {
        this.keyColumn = keyColumn;
        this.keyDirection = keyDirection;
    }

    public static ReviewSort parse(String value) {
        if (value == null || value.isBlank()) {
            return NEWEST;
        }
        try {
            return valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ReviewException.badRequest("INVALID_SORT", "Geçersiz sıralama seçeneği.");
        }
    }

    String orderBy() {
        String tail = "r.created_at DESC, r.id DESC";
        return keyColumn == null ? tail : keyColumn + " " + keyDirection + ", " + tail;
    }

    /** İmleçteki anahtar bu sıralama için olabilir mi: NEWEST'te 0, puanda 1..5, oy sayısında 0 ve üstü. */
    boolean isValidKey(int key) {
        return switch (this) {
            case NEWEST -> key == 0;
            case HIGHEST, LOWEST -> key >= 1 && key <= 5;
            case HELPFUL -> key >= 0;
        };
    }

    /** Son görülen satırdan sonrası; parametreler :key, :createdAt, :id. */
    String after() {
        String tail = "(r.created_at, r.id) < (:createdAt, :id)";
        if (keyColumn == null) {
            return tail;
        }
        String beyond = "DESC".equals(keyDirection) ? "<" : ">";
        return "(" + keyColumn + " " + beyond + " :key OR (" + keyColumn + " = :key AND " + tail + "))";
    }
}
