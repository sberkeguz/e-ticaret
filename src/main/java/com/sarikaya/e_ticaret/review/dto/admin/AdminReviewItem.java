package com.sarikaya.e_ticaret.review.dto.admin;

import java.time.Instant;
import java.util.List;

/**
 * Admin yorum listesinin satırı.
 *
 * @param filterReasons filtrenin yakaladığı sebep kodları (PROFANITY, LINK, CONTACT, REPEATED_CHARS, ALL_CAPS);
 *                      yakalanan kelimenin kendisi yoktur
 * @param rejectReasons bütün ret sebepleri (rejectReason ilkidir; eski istemciler için kalır)
 * @param purchaseValid yorumcunun bu ürünü içeren teslim edilmiş ve ödemesi alınmış siparişi hâlâ var mı
 *                      (iptal/iade sonrası false); her istekte siparişlerden hesaplanır
 */
public record AdminReviewItem(long id, long productId, String productName, int rating, String text,
                              String displayName, String nameDisplay, String status, List<String> filterReasons,
                              String rejectReason, List<String> rejectReasons, String hideNote, int helpfulCount, Instant createdAt,
                              Instant editedAt, Instant moderatedAt, Instant updatedAt, boolean purchaseValid, AdminReviewUser user) {
}
