package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Bitişik ve bozuk yazılmış küfür: kelime listesi boşken bile incelemeye düşer, masum kelimeler geçer. */
class GluedProfanityTest {
    private static final FilterTerms EMPTY = FilterTerms.of(List.of());

    @ParameterizedTest
    @ValueSource(strings = {
            // Canlıda filtreden geçen üç yorum (2026-12-11)
            "harika aamınakoyim", "ürün harika hayamınakoyim", "harika huamua koyim",
            "AMINAKOYAYIM böyle ürünün", "4m1n4koyim", "amınakodumun kargosu", "aminagoyim", "amnakoyim",
            "çokorospuçocuğu", "hassiktir ya", "siktirgit", "bugötverenler", "ananısikeyim", "a m ı n a k o y i m"})
    void gluedSwearingGoesToReview(String text) {
        assertEquals(Set.of(FilterReason.PROFANITY), ReviewContentFilter.check(text, EMPTY));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Arabamın camına koydum, çok güzel durdu.", "Akşamına kargo geldi, dolaba koyacağım.",
            "Tamamına bayıldım.", "Adamına göre değişir.", "Ortamına koyunca hoş oldu.", "Rengi biraz eksiktir.",
            "Beşiktaş atkısı, parçalar eksiktir.", "Vidayı sıktığım halde oynuyor.", "Sıktım ama olmadı.",
            "Laminant parke üzerinde kullandım.", "Kafama göre aldım.", "Anlamına uygun bir hediye.",
            "Amacına uygun, koyu renkli.", "Programına koymuş, memnunum.", "Yamuk gelmiş, koyu renk."})
    void innocentWordsPass(String text) {
        assertEquals(Set.of(), ReviewContentFilter.check(text, EMPTY));
    }
}
