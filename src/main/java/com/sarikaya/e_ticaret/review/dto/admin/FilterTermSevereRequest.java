package com.sarikaya.e_ticaret.review.dto.admin;

/** Kelimenin "kesin küfür" işareti: true ise eşleşen yorum yöneticiye sorulmadan reddedilir. Zorunlu (boş → 400). */
public record FilterTermSevereRequest(Boolean severe) {
}
