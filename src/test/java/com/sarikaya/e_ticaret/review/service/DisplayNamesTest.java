package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Mağazada görünen isim (KVKK): sunucuda hesaplanır, sansürlü seçimde açık isim sızmaz. */
class DisplayNamesTest {

    @Test
    void fullMaskedAndInitialsForTwoWordName() {
        assertEquals(new DisplayNames.Result("Berke Güz", NameDisplay.FULL),
                DisplayNames.compute("Berke", "Güz", NameDisplay.FULL));
        assertEquals(new DisplayNames.Result("B**** G**", NameDisplay.MASKED),
                DisplayNames.compute("Berke", "Güz", NameDisplay.MASKED));
        assertEquals(new DisplayNames.Result("B. G.", NameDisplay.INITIALS),
                DisplayNames.compute("Berke", "Güz", NameDisplay.INITIALS));
    }

    @Test
    void extraWhitespaceIsCollapsed() {
        assertEquals("Berke Güz", DisplayNames.compute("  Berke ", " Güz  ", NameDisplay.FULL).text());
    }

    @Test
    void multiWordFirstNameMasksEveryWord() {
        assertEquals("A** R*** Y*****", DisplayNames.compute("Ali Rıza", "Yılmaz", NameDisplay.MASKED).text());
        assertEquals("A. R. Y.", DisplayNames.compute("Ali Rıza", "Yılmaz", NameDisplay.INITIALS).text());
        assertEquals("Ali Rıza Yılmaz", DisplayNames.compute("Ali Rıza", "Yılmaz", NameDisplay.FULL).text());
    }

    @Test
    void turkishLettersAreCountedAsSingleLettersAndUppercasedInTurkish() {
        // "ışık" → baş harf Türkçe büyük harfle "I", "iğde" → "İ"; her harf tek yıldız.
        assertEquals("I*** İ***", DisplayNames.compute("ışık", "iğde", NameDisplay.MASKED).text());
        assertEquals("I. İ.", DisplayNames.compute("ışık", "iğde", NameDisplay.INITIALS).text());
        assertEquals("Ç** Ş****", DisplayNames.compute("Çağ", "Şükrü", NameDisplay.MASKED).text());
    }

    @Test
    void maskedNameDoesNotRevealAnyLetterButTheFirst() {
        String masked = DisplayNames.compute("Berke", "Güz", NameDisplay.MASKED).text();
        assertFalse(masked.contains("erke"));
        assertFalse(masked.contains("üz"));
    }

    @Test
    void singleWordNameWithoutLastName() {
        assertEquals(new DisplayNames.Result("B****", NameDisplay.MASKED),
                DisplayNames.compute("Berke", null, NameDisplay.MASKED));
        assertEquals("B.", DisplayNames.compute("Berke", "  ", NameDisplay.INITIALS).text());
        assertEquals("G**", DisplayNames.compute(null, "Güz", NameDisplay.MASKED).text());
    }

    @Test
    void fullNameIsRejectedWhenFirstOrLastNameIsMissing() {
        assertThrows(BadRequestException.class, () -> DisplayNames.compute("Berke", null, NameDisplay.FULL));
        assertThrows(BadRequestException.class, () -> DisplayNames.compute("", "Güz", NameDisplay.FULL));
        assertThrows(BadRequestException.class, () -> DisplayNames.compute(null, null, NameDisplay.FULL));
    }

    @Test
    void bothNamesEmptyGivesStoreCustomer() {
        assertEquals(new DisplayNames.Result("Mağaza müşterisi", NameDisplay.ANON),
                DisplayNames.compute(null, null, NameDisplay.MASKED));
        assertEquals(new DisplayNames.Result("Mağaza müşterisi", NameDisplay.ANON),
                DisplayNames.compute(" ", "\t", NameDisplay.INITIALS));
    }

    @Test
    void anonAndNullAreNotUserChoices() {
        assertThrows(BadRequestException.class, () -> DisplayNames.compute("Berke", "Güz", NameDisplay.ANON));
        assertThrows(BadRequestException.class, () -> DisplayNames.compute("Berke", "Güz", null));
    }

    @Test
    void nameWithoutAnyLetterCountsAsEmpty() {
        assertEquals(NameDisplay.ANON, DisplayNames.compute("-", "...", NameDisplay.MASKED).mode());
    }

    @Test
    void optionsOfferFullOnlyWhenBothNamesExist() {
        DisplayNames.Options options = DisplayNames.options("Berke", "Güz");
        assertEquals("Berke Güz", options.full());
        assertEquals("B**** G**", options.masked());
        assertEquals("B. G.", options.initials());

        DisplayNames.Options partial = DisplayNames.options("Berke", null);
        assertNull(partial.full());
        assertEquals("B****", partial.masked());

        DisplayNames.Options none = DisplayNames.options(null, null);
        assertNull(none.full());
        assertEquals("Mağaza müşterisi", none.masked());
        assertEquals("Mağaza müşterisi", none.initials());
    }

    @Test
    void tooLongResultKeepsWholeWordsAndEndsWithEllipsis() {
        String manyWords = "a b c d e f g h i j k l m n o p q r s t u v w x y z a b c d"; // 30 kelime
        String shown = DisplayNames.compute(manyWords, manyWords, NameDisplay.INITIALS).text();

        assertEquals(DisplayNames.MAX_LENGTH, 130);
        assertTrue(shown.length() <= DisplayNames.MAX_LENGTH, shown.length() + "");
        assertTrue(shown.startsWith("A. B. C. "));
        assertTrue(shown.endsWith(".…"), shown);
    }

    @Test
    void invisibleCharactersAreRemovedFromNames() {
        assertEquals("Ali Veli", DisplayNames.compute("A​li‮", "﻿Veli", NameDisplay.FULL).text());
        assertEquals("A** V***", DisplayNames.compute("A​li", "Veli⁦", NameDisplay.MASKED).text());
    }

    @Test
    void textNeverContainsNull() {
        String[] values = {null, "", " ", "Berke", "Güz"};
        for (String first : values) {
            for (String last : values) {
                DisplayNames.Options options = DisplayNames.options(first, last);
                for (String text : new String[]{options.full(), options.masked(), options.initials()}) {
                    if (text != null) {
                        assertFalse(text.toLowerCase().contains("null"), first + "/" + last + " → " + text);
                        assertFalse(text.isBlank(), first + "/" + last);
                    }
                }
            }
        }
    }
}
