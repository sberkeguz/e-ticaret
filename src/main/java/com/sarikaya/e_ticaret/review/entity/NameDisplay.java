package com.sarikaya.e_ticaret.review.entity;

/**
 * Yorumda görünen ismin biçimi. Kullanıcı FULL, MASKED ya da INITIALS seçer; ANON yalnızca ad ve soyad
 * ikisi de boşken sunucunun yazdığı biçimdir ("Mağaza müşterisi"), kullanıcı seçemez.
 */
public enum NameDisplay {
    FULL,
    MASKED,
    INITIALS,
    ANON
}
