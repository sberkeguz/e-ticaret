package com.sarikaya.e_ticaret.review.filter;

import com.sarikaya.e_ticaret.review.entity.RejectReason;

/**
 * Filtrenin yorumu incelemeye düşürme sebebi. Yorumda yalnızca bu kod saklanır, yakalanan metin saklanmaz.
 * Kullanıcıya gösterilecek kısa açıklama, karşılık gelen ret sebebinden gelir.
 */
public enum FilterReason {
    PROFANITY(RejectReason.INAPPROPRIATE),
    /** "Kesin küfür" işaretli kelime: yorum yöneticiye sorulmadan reddedilir (sahip kararı 2026-12-09). */
    PROFANITY_SEVERE(RejectReason.INAPPROPRIATE),
    LINK(RejectReason.LINK),
    CONTACT(RejectReason.CONTACT),
    REPEATED_CHARS(RejectReason.FORMAT),
    ALL_CAPS(RejectReason.FORMAT),
    /** Kelime listesi değil, kötü içerik modeli (review-ai-service) yakaladı; yayındaki yorum incelemeye çekildi. */
    AI_OFFENSIVE(RejectReason.INAPPROPRIATE),
    /** Yorumun konularının hiçbiri ürünün türüne uymuyor (bkz. ProductTypes); yorum incelemeye çekildi, ret yok. */
    AI_OFF_PRODUCT(RejectReason.OFF_PRODUCT);

    private final RejectReason rejectReason;

    FilterReason(RejectReason rejectReason) {
        this.rejectReason = rejectReason;
    }

    /** Admin reddederken önerilecek ve kullanıcıya gösterilecek sebep. */
    public RejectReason rejectReason() {
        return rejectReason;
    }
}
