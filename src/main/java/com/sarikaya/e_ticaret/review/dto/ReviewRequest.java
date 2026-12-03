package com.sarikaya.e_ticaret.review.dto;

import com.sarikaya.e_ticaret.annotation.StrictInteger;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;

/**
 * Yorum yazma/düzenleme gövdesi. Puan katı tam sayıdır ("5" ya da 4.5 kabul edilmez). Metin isteğe bağlı;
 * denetimi ve temizliği {@code ReviewText} yapar. Görünen isim FULL, MASKED ya da INITIALS olmalıdır.
 */
public record ReviewRequest(@StrictInteger Integer rating, String text, NameDisplay nameDisplay) {
}
