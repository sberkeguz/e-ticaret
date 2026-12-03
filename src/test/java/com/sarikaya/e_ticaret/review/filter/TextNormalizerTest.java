package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TextNormalizerTest {

    @Test
    void stripInvisibleRemovesDirectionAndZeroWidthCharactersOnly() {
        assertEquals("abc", TextNormalizer.stripInvisible("a‮b​c"));
        assertEquals("abc", TextNormalizer.stripInvisible("﻿a⁦b⁩‎c‏"));
        assertEquals("abc", TextNormalizer.stripInvisible("a­b⁠c"));
        // Emoji birleştirici (ZWJ) ve satır sonları korunur; metnin kendisi değişmez.
        assertEquals("👨‍👩‍👧", TextNormalizer.stripInvisible("👨‍👩‍👧"));
        assertEquals("Çok güzel.\nTeşekkürler İyi", TextNormalizer.stripInvisible("Çok güzel.\nTeşekkürler İyi"));
        assertNull(TextNormalizer.stripInvisible(null));
    }

    @Test
    void variationSelectorsCannotCarryHiddenData() {
        // Emoji sunum seçicisi (tek FE0F) korunur.
        assertEquals("❤️ güzel", TextNormalizer.stripInvisible("❤️ güzel"));
        // Art arda seçiciler (veri taşıma) teke iner; ek düzlemdeki seçiciler (U+E0100–E01EF) silinir.
        assertEquals("a️", TextNormalizer.stripInvisible("a️︁︂️"));
        String supplement = new StringBuilder("a").appendCodePoint(0xE0100).appendCodePoint(0xE01EF).append('b').toString();
        assertEquals("ab", TextNormalizer.stripInvisible(supplement));
    }

    @Test
    void lookalikeCyrillicAndGreekLettersBecomeLatinForMatching() {
        assertEquals("salak", TextNormalizer.forWords("ѕаlаk"));
        assertEquals("aptal", TextNormalizer.forWords("АРТАL"));
        assertEquals("opa", TextNormalizer.forWords("ορα"));
        // Kiril с, "s" harfidir; tamamen Kiril yazım da Latin'e iner.
        assertEquals("salak", TextNormalizer.forWords("сalak"));
        assertEquals("salak", TextNormalizer.forWords("САЛАК"));
    }

    @Test
    void exactTermsKeepTurkishLetters() {
        assertEquals("piç", TextNormalizer.normalizeTerm("PİÇ", MatchType.EXACT));
        assertEquals("pic", TextNormalizer.normalizeTerm("PİÇ", MatchType.WORD));
        assertNull(TextNormalizer.normalizeTerm("пиç", MatchType.EXACT));
    }

    @Test
    void basicFormIsLowercaseTurkishFoldedWithoutInvisibleCharacters() {
        assertEquals("sik isik cogu guzel", TextNormalizer.basic("ŞIK Işık ÇOĞU güzel"));
        assertEquals("istanbul", TextNormalizer.basic("İSTANBUL"));
        assertEquals("salak", TextNormalizer.basic("ｓａ​ｌａｋ"));
        assertEquals("05321234567", TextNormalizer.basic("05321234567")); // rakamlar korunur
    }

    @Test
    void wordFormUndoesDisguises() {
        assertEquals("satici salak gibi", TextNormalizer.forWords("Satıcı s.a.l.a.k gibi"));
        assertEquals("salak", TextNormalizer.forWords("S A L A K"));
        assertEquals("salak", TextNormalizer.forWords("salaaak"));
        assertEquals("salak", TextNormalizer.forWords("$4l@k"));
        // İki tek harf birleştirilmez (normal cümlede sık görülür).
        assertEquals("o a ise", TextNormalizer.forWords("o a ise"));
    }

    @Test
    void normalizeTermGivesASingleLowercaseWordOrNull() {
        assertEquals("serefsiz", TextNormalizer.normalizeTerm("Şerefsiz"));
        assertEquals("yarak", TextNormalizer.normalizeTerm("yarrak"));
        assertNull(TextNormalizer.normalizeTerm("iki kelime"));
        assertNull(TextNormalizer.normalizeTerm(" "));
        assertNull(TextNormalizer.normalizeTerm("a"));
    }
}
