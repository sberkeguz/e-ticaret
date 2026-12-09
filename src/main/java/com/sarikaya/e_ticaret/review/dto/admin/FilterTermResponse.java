package com.sarikaya.e_ticaret.review.dto.admin;

import java.time.Instant;

/**
 * Yasaklı kelime. Liste yalnızca etkin kelimeleri döner; normalizedTerm filtrenin eşleştirdiği biçimdir. severe: kesin
 * küfür (eşleşen yorum yöneticiye sorulmadan reddedilir).
 */
public record FilterTermResponse(long id, String term, String normalizedTerm, String matchType, boolean active,
                                 boolean severe,
                                 Instant createdAt) {
}
