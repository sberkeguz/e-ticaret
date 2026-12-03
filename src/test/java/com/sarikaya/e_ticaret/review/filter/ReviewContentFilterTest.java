package com.sarikaya.e_ticaret.review.filter;

import com.sarikaya.e_ticaret.review.entity.RejectReason;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Kural tabanlı filtre. Her kural için en az bir yakalama ve bir yanlış alarm örneği.
 * Filtre yorumu reddetmez; takılan yorum incelemeye düşer, sebep kodları saklanır.
 */
class ReviewContentFilterTest {
    private static final FilterTerms TERMS = FilterTerms.of(List.of(
            new FilterTerms.Term("salak", MatchType.PREFIX),
            new FilterTerms.Term("şerefsiz", MatchType.PREFIX),
            new FilterTerms.Term("amk", MatchType.WORD),
            new FilterTerms.Term("sikerim", MatchType.WORD)));

    private static Set<FilterReason> check(String text) {
        return ReviewContentFilter.check(text, TERMS);
    }

    private static void caught(FilterReason reason, String text) {
        assertTrue(check(text).contains(reason), reason + " yakalanmalı: " + text);
    }

    private static void notCaught(FilterReason reason, String text) {
        assertFalse(check(text).contains(reason), reason + " yanlış alarm: " + text);
    }

    @Test
    void cleanReviewPasses() {
        assertEquals(Set.of(), check("Domatesler çok tazeydi, paketleme özenliydi. Teşekkürler!"));
        assertEquals(Set.of(), check(null));
        assertEquals(Set.of(), check("   "));
    }

    // --- Küfür / hakaret listesi ---

    @Test
    void profanityInItsCommonDisguises() {
        caught(FilterReason.PROFANITY, "Satıcı salak");
        caught(FilterReason.PROFANITY, "Satıcı SALAK");
        caught(FilterReason.PROFANITY, "Satıcı s.a.l.a.k gibi davrandı");
        caught(FilterReason.PROFANITY, "Satıcı S A L A K gibi davrandı");
        caught(FilterReason.PROFANITY, "Satıcı s - a - l - a - k");
        caught(FilterReason.PROFANITY, "Satıcı salaaaak");
        caught(FilterReason.PROFANITY, "Satıcı şalak");
        caught(FilterReason.PROFANITY, "Satıcı s4l4k");
        caught(FilterReason.PROFANITY, "Satıcı $@l@k");
        caught(FilterReason.PROFANITY, "Satıcı sa​lak");
        caught(FilterReason.PROFANITY, "Satıcı sa‮lak");
        caught(FilterReason.PROFANITY, "Satıcı ｓａｌａｋ");
        caught(FilterReason.PROFANITY, "Hepsi salaklar");
        caught(FilterReason.PROFANITY, "SEREFSIZ satıcı");
        caught(FilterReason.PROFANITY, "şerefsizler");
        caught(FilterReason.PROFANITY, "amk ya");
    }

    @Test
    void profanityFalseAlarms() {
        notCaught(FilterReason.PROFANITY, "Salatalık çok tazeydi");
        notCaught(FilterReason.PROFANITY, "Amasya elması çok tatlı");
        notCaught(FilterReason.PROFANITY, "Şikayetim yok, teşekkürler");
        notCaught(FilterReason.PROFANITY, "amkara diye bir şey yok"); // WORD kuralı yalnızca tam kelime
        notCaught(FilterReason.PROFANITY, "Ürün o kadar da iyi değil ama fena da değil");
    }

    // --- Bağlantı ---

    @Test
    void links() {
        caught(FilterReason.LINK, "Daha ucuzu http://ornek.com adresinde");
        caught(FilterReason.LINK, "HTTPS://ornek.net");
        caught(FilterReason.LINK, "www.ornek-site.org");
        caught(FilterReason.LINK, "ornekmagaza.com.tr den alın");
        caught(FilterReason.LINK, "site nokta com");
        caught(FilterReason.LINK, "ornek dot com");
        caught(FilterReason.LINK, "ornek[.]com");
        caught(FilterReason.LINK, "w​ww.ornek.com");
    }

    @Test
    void linkFalseAlarms() {
        notCaught(FilterReason.LINK, "Ürün güzeldi.Tavsiye ederim");
        notCaught(FilterReason.LINK, "Bu nokta çok önemli: tazelik");
        notCaught(FilterReason.LINK, "Puanım 4.5 civarı");
        notCaught(FilterReason.LINK, "1 kg elma");
    }

    // --- Telefon ve e-posta ---

    @Test
    void phoneNumbers() {
        caught(FilterReason.CONTACT, "Beni arayın 0532 123 45 67");
        caught(FilterReason.CONTACT, "Beni arayın +90 532 123 45 67");
        caught(FilterReason.CONTACT, "Beni arayın 05321234567");
        caught(FilterReason.CONTACT, "Beni arayın 532-123-4567");
        caught(FilterReason.CONTACT, "Beni arayın (0532) 123 45 67");
        caught(FilterReason.CONTACT, "Numara 0212 555 66 77");
    }

    @Test
    void phoneFalseAlarms() {
        notCaught(FilterReason.CONTACT, "Telefon kılıfı 5 numara");
        notCaught(FilterReason.CONTACT, "1 kg elma");
        notCaught(FilterReason.CONTACT, "2 kg 500 gr geldi, 3 tane ezikti");
        notCaught(FilterReason.CONTACT, "12.11.2026 tarihinde geldi");
        notCaught(FilterReason.CONTACT, "Fiyatı 1.250 TL idi");
    }

    @Test
    void emails() {
        caught(FilterReason.CONTACT, "Yazın: a@b.com");
        caught(FilterReason.CONTACT, "Yazın: Ali.Veli@Ornek.com.tr");
        caught(FilterReason.CONTACT, "Yazın: ali [at] mail");
        caught(FilterReason.CONTACT, "Yazın: ali (at) mail nokta com");
    }

    @Test
    void emailFalseAlarms() {
        notCaught(FilterReason.CONTACT, "Fiyat/performans @ iyi");
        notCaught(FilterReason.CONTACT, "Paket at kapıya bırakılmıştı");
    }

    // --- Biçim ---

    @Test
    void elevenSameCharactersAreCaughtTenPass() {
        caught(FilterReason.REPEATED_CHARS, "Harika" + "!".repeat(11));
        caught(FilterReason.REPEATED_CHARS, "Harik" + "a".repeat(11));
        caught(FilterReason.REPEATED_CHARS, "Harik" + "aaaaa​aaaaaa");
        caught(FilterReason.REPEATED_CHARS, "Harika " + "😀".repeat(11));
        notCaught(FilterReason.REPEATED_CHARS, "Harika" + "!".repeat(10));
        notCaught(FilterReason.REPEATED_CHARS, "Harika" + " ".repeat(20) + "ürün");
    }

    @Test
    void longAllCapsTextIsCaughtShortOnePasses() {
        caught(FilterReason.ALL_CAPS, "BU ÜRÜN ÇOK KÖTÜ GELDİ HEPSİ EZİKTİ ASLA ALMAYIN");
        notCaught(FilterReason.ALL_CAPS, "SÜPER");
        notCaught(FilterReason.ALL_CAPS, "SÜPER ürün, çok TAZE geldi, herkese tavsiye ederim");
        // Tam 29 büyük harf: sınırın altında.
        notCaught(FilterReason.ALL_CAPS, "ABCDEFGHIJ KLMNOPRSTU VYZABCDEF 123");
        caught(FilterReason.ALL_CAPS, "ABCDEFGHIJ KLMNOPRSTU VYZABCDEFG 123");
    }

    @Test
    void severalReasonsAtOnce() {
        assertEquals(Set.of(FilterReason.PROFANITY, FilterReason.LINK, FilterReason.CONTACT),
                check("salak satıcı, www.ornek.com ya da 0532 123 45 67"));
    }

    @Test
    void exactTermsNeedTheirTurkishLetters() {
        FilterTerms terms = FilterTerms.of(List.of(new FilterTerms.Term("piç", MatchType.EXACT)));
        assertEquals(Set.of(FilterReason.PROFANITY), ReviewContentFilter.check("Satıcı piç", terms));
        assertEquals(Set.of(FilterReason.PROFANITY), ReviewContentFilter.check("PİÇ", terms));
        assertEquals(Set.of(FilterReason.PROFANITY), ReviewContentFilter.check("PIÇ", terms));
        assertEquals(Set.of(FilterReason.PROFANITY), ReviewContentFilter.check("p.i.ç herif", terms));
        assertEquals(Set.of(FilterReason.PROFANITY), ReviewContentFilter.check("piiiç", terms));
        // Türkçe harfi olmayan aynı yazım İngilizce kelimedir (ör. "pic" = resim / mikrodenetleyici).
        assertEquals(Set.of(), ReviewContentFilter.check("PIC microcontroller ile çalışıyor", terms));
        assertEquals(Set.of(), ReviewContentFilter.check("pic yükledim", terms));
        assertEquals(Set.of(), ReviewContentFilter.check("piçler", terms)); // EXACT tam kelimedir
    }

    @Test
    void phoneHiddenInsideALongerNumberSequenceIsStillCaught() {
        caught(FilterReason.CONTACT, "Arayın 0532 123 45 67 2024");
        caught(FilterReason.CONTACT, "2024 0532 123 45 67");
        caught(FilterReason.CONTACT, "0090 532 123 45 67");
        caught(FilterReason.CONTACT, "Sabit hat 0 212 555 66 77");
        notCaught(FilterReason.CONTACT, "05.05.2024 - 05.05.2025 arası");
        notCaught(FilterReason.CONTACT, "2021, 2022, 2023, 2024 sezonları");
    }

    @Test
    void capitalisedRealDomainsAreStillLinks() {
        caught(FilterReason.LINK, "Ornek.Com adresinden alın");
        caught(FilterReason.LINK, "ORNEK.NET");
        caught(FilterReason.LINK, "ornek.net");
        caught(FilterReason.LINK, "Ornek.Com.Tr");
        notCaught(FilterReason.LINK, "Kargo hızlıydı.Net olarak söylüyorum");
    }

    @Test
    void reasonsMapToUserFacingRejectReasons() {
        assertEquals(RejectReason.INAPPROPRIATE, FilterReason.PROFANITY.rejectReason());
        assertEquals(RejectReason.LINK, FilterReason.LINK.rejectReason());
        assertEquals(RejectReason.CONTACT, FilterReason.CONTACT.rejectReason());
        assertEquals(RejectReason.FORMAT, FilterReason.REPEATED_CHARS.rejectReason());
        assertEquals(RejectReason.FORMAT, FilterReason.ALL_CAPS.rejectReason());
        assertEquals("okunması zor biçim", RejectReason.FORMAT.label());
    }
}
