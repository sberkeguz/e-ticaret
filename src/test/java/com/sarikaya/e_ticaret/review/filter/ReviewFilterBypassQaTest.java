package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * QA (P5 turu): ReviewContentFilterQaTest'in kabul edilen atlatmalar listesinde olmayan telefon ve alan adı
 * biçimleri. Yanlış alarm kontrolü: aynı ayırıcılarla yazılmış olağan Türkçe cümleler yakalanmamalı.
 */
class ReviewFilterBypassQaTest {
    private static final FilterTerms TERMS = FilterTerms.of(List.of());

    /** QA-HATA (düşük): klavyede kolay yazılan ayırıcılarla telefon numarası filtreden geçiyor. */
    @Test
    void phoneWithCommonKeyboardSeparatorsIsCaught() {
        List<String> missed = new ArrayList<>();
        for (String text : List.of(
                "Bilgi için arayın 0532|123|45|67 kolay gelsin",
                "Bilgi için arayın 0532:123:45:67 kolay gelsin",
                "Bilgi için arayın 0532+123+45+67 kolay gelsin",
                "Bilgi için arayın 0532~123~45~67 kolay gelsin",
                "Bilgi için arayın 0532;123;45;67 kolay gelsin")) {
            if (!ReviewContentFilter.check(text, TERMS).contains(FilterReason.CONTACT)) {
                missed.add(text);
            }
        }
        assertEquals(List.of(), missed);
    }

    /** QA-HATA (düşük): listede olmayan yaygın uzantılı alan adları bağlantı sayılmıyor. */
    @Test
    void domainsWithOtherCommonTldsAreCaught() {
        List<String> missed = new ArrayList<>();
        for (String text : List.of(
                "Daha ucuzu rakipdukkan.store adresinde var",
                "Daha ucuzu rakipdukkan.club adresinde var",
                "Daha ucuzu rakipdukkan.dev adresinde var",
                "Daha ucuzu rakipdukkan.de adresinde var",
                "Daha ucuzu rakipdukkan.ru adresinde var")) {
            if (!ReviewContentFilter.check(text, TERMS).contains(FilterReason.LINK)) {
                missed.add(text);
            }
        }
        assertEquals(List.of(), missed);
    }

    /** Regresyon (yeşil olmalı): olağan cümlelerde saat, puan ve fiyat yanlış alarm vermez. */
    @Test
    void ordinaryNumbersAreNotContact() {
        for (String text : List.of(
                "Kargo 14:30'da geldi, 2 gün sürdü.",
                "Puanım 4/5, fiyatı 1.299 TL idi.",
                "Beden 38-40 arası uyuyor, 2024 modeli.")) {
            assertEquals(false, ReviewContentFilter.check(text, TERMS).contains(FilterReason.CONTACT), text);
        }
    }
}
