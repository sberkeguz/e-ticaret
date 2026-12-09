package com.sarikaya.e_ticaret.review.dto;

import java.time.Instant;

/**
 * Yorumun sahibine dönen hali: mağazadaki alanlar (StoreReview) + durum, durum açıklaması ve görünen isim
 * seçimi. Yalnızca yazma uçlarının ve /me'nin yanıtıdır; kullanıcı numarası ya da iletişim bilgisi içermez.
 *
 * @param statusReason  REJECTED ise ilk sebep kodu (LINK, CONTACT, INAPPROPRIATE, FORMAT), değilse null
 * @param statusReasons REJECTED ise bütün sebep kodları, değilse boş liste
 */
public record OwnReview(long id, int rating, String text, String displayName, Instant createdAt, boolean edited,
                        boolean verifiedPurchase, int helpfulCount, boolean votedByMe, boolean mine,
                        String status, String statusReason, java.util.List<String> statusReasons,
                        String nameDisplay) {
}
