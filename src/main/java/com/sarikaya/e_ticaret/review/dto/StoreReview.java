package com.sarikaya.e_ticaret.review.dto;

import java.time.Instant;

/**
 * Mağazada görünen yorum. KVKK: hiçbir kullanıcı alanı (id, ad, kullanıcı adı, e-posta) yoktur; yalnızca
 * kayıt anında hesaplanmış displayName. mine ve votedByMe sunucuda, isteği yapana göre hesaplanır.
 */
public record StoreReview(
        long id,
        int rating,
        String text,
        String displayName,
        Instant createdAt,
        boolean edited,
        boolean verifiedPurchase,
        int helpfulCount,
        boolean votedByMe,
        boolean mine
) {
}
