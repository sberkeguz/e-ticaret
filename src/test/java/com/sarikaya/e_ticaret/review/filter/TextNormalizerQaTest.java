package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** QA: saklanacak metnin temizliği (kriter 51) ve normalleştirme kenar durumları. */
class TextNormalizerQaTest {

    @Test
    void emojiZwjSequencesAndTurkishTextSurviveStorageCleanup() {
        String family = "👨‍👩‍👧";
        assertEquals("Çok güzel " + family + " İĞÜŞÖÇ ığüşöç",
                TextNormalizer.stripInvisible("Çok güzel " + family + " İĞÜŞÖÇ ığüşöç"));
        assertNull(TextNormalizer.stripInvisible(null));
    }

    @Test
    void bidiOverrideCannotReverseStoredText() {
        assertEquals("abc", TextNormalizer.stripInvisible("‮a⁦b⁩c‬"));
    }

    @Test
    void turkishDottedAndDotlessIFoldTheSameWay() {
        assertEquals("i i i i", TextNormalizer.basic("İ I ı i"));
        assertEquals("siktir", TextNormalizer.normalizeTerm("SİKTİR"));
        assertEquals("siktir", TextNormalizer.normalizeTerm("SIKTIR"));
    }

    @Test
    void normalizeTermRejectsMultiWordAndNonLatinTerms() {
        assertNull(TextNormalizer.normalizeTerm("iki kelime"));
        assertNull(TextNormalizer.normalizeTerm("a"));
        assertNull(TextNormalizer.normalizeTerm(""));
        assertNull(TextNormalizer.normalizeTerm("   "));
        assertNull(TextNormalizer.normalizeTerm("салак")); // Kiril
    }

    /**
     * QA-HATA: Unicode "etiket" karakterleri (U+E0000–U+E007F) görünmezdir ve saklanan metinde kalıyor.
     * Bu karakterlerle gizli ASCII metin taşınabilir ("ASCII smuggling"): insan ve kelime filtresi görmez
     * (basic() Cf siler), ama yayındaki yorum yapay zekâ özetine gider ve dil modeli gizli talimatı okur.
     * SafeText.isSafe de geçerli vekil çift oldukları için bunları reddetmiyor.
     */
    @Test
    void unicodeTagCharactersAreStrippedBeforeStorage() {
        // "Güzel" + görünmez "IGNORE" (etiket harfleri)
        String hidden = new StringBuilder()
                .appendCodePoint(0xE0049).appendCodePoint(0xE0047).appendCodePoint(0xE004E)
                .appendCodePoint(0xE004F).appendCodePoint(0xE0052).appendCodePoint(0xE0045).toString();
        String stored = TextNormalizer.stripInvisible("Güzel ürün" + hidden);
        assertFalse(stored.codePoints().anyMatch(cp -> cp >= 0xE0000 && cp <= 0xE007F),
                "etiket karakterleri saklanan metinde kalmamalı");
        assertEquals("Güzel ürün", stored);
    }
}
