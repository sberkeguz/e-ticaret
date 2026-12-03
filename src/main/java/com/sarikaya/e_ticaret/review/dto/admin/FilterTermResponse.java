package com.sarikaya.e_ticaret.review.dto.admin;

import java.time.Instant;

/** Yasaklı kelime. Liste yalnızca etkin kelimeleri döner; normalizedTerm filtrenin eşleştirdiği biçimdir. */
public record FilterTermResponse(long id, String term, String normalizedTerm, String matchType, boolean active,
                                 Instant createdAt) {
}
