package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: filtreyi atlatma denemeleri, gerçek ürün yorumlarında yanlış alarm ve kötü niyetli uzun girdi.
 * Yeşil testler regresyon korumasıdır; "QA-HATA" ile işaretli testler bulunan hataları gösterir.
 * <p>
 * Kabul edilebilir sayılan (test edilmeyen) atlatmalar: kelimenin ortasına emoji ("sa😀lak"), kısmi ayırma
 * ("sa lak", "s.alak"), satır satır yazma, l yerine 1/I ("sa1ak", "APTAI"), küçük büyük harf (ꜱᴀʟᴀᴋ),
 * Hangul dolgu harfi, yazıyla telefon ("beş üç iki..."), Arap-Hint rakamları, keycap emoji rakamlar,
 * emoji ile ayrılmış rakamlar, "w w w . site . com" / "site . com" / "site。com", "@kullanici" sosyal hesap.
 */
class ReviewContentFilterQaTest {
    private static final FilterTerms TERMS = FilterTerms.of(List.of(
            new FilterTerms.Term("salak", MatchType.PREFIX),
            new FilterTerms.Term("aptal", MatchType.PREFIX),
            new FilterTerms.Term("şerefsiz", MatchType.PREFIX),
            new FilterTerms.Term("amk", MatchType.WORD),
            new FilterTerms.Term("piç", MatchType.WORD),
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

    // ---------------------------------------------------------------- regresyon (yeşil)

    @Test
    void invisibleAndLookalikeDisguisesAreCaught() {
        caught(FilterReason.PROFANITY, "Satıcı sa​lak");          // sıfır genişlikli boşluk
        caught(FilterReason.PROFANITY, "Satıcı sa‍lak");          // ZWJ
        caught(FilterReason.PROFANITY, "Satıcı sa­lak");          // yumuşak tire
        caught(FilterReason.PROFANITY, "Satıcı sa⁠lak");          // kelime birleştirici
        caught(FilterReason.PROFANITY, "Satıcı s̶a̶l̶a̶k̶"); // üstü çizili
        caught(FilterReason.PROFANITY, "Satıcı sálak");          // birleşen aksan
        caught(FilterReason.PROFANITY, "Satıcı ｓａｌａｋ");             // tam genişlik
        caught(FilterReason.PROFANITY, "Satıcı 𝐬𝐚𝐥𝐚𝐤"); // matematik kalın
        caught(FilterReason.PROFANITY, "Satıcı ⓢⓐⓛⓐⓚ");                 // daire içi
        caught(FilterReason.PROFANITY, "Satıcı s⃝a⃝l⃝a⃝k⃝");               // çevreleyen işaret
    }

    @Test
    void turkishCaseLeetAndSpacingVariantsAreCaught() {
        caught(FilterReason.PROFANITY, "ŞEREFSİZ satıcı");
        caught(FilterReason.PROFANITY, "SEREFSIZ satıcı");              // Türkçe olmayan klavye
        caught(FilterReason.PROFANITY, "şerefsizler");
        caught(FilterReason.PROFANITY, "PİÇ");
        caught(FilterReason.PROFANITY, "SİKERİM");
        caught(FilterReason.PROFANITY, "s4l4k satıcı");
        caught(FilterReason.PROFANITY, "5@l@k satıcı");
        caught(FilterReason.PROFANITY, "salakkkkk");
        caught(FilterReason.PROFANITY, "s_a_l_a_k");
        caught(FilterReason.PROFANITY, "s . a . l . a . k");
        caught(FilterReason.PROFANITY, "s😀a😀l😀a😀k");
        caught(FilterReason.PROFANITY, "A M K");
        caught(FilterReason.PROFANITY, "a.m.k");
        caught(FilterReason.PROFANITY, "4mk");
        caught(FilterReason.PROFANITY, "aptallık");
    }

    @Test
    void linkPhoneAndEmailVariantsAreCaught() {
        caught(FilterReason.LINK, "SİTE.COM");
        caught(FilterReason.LINK, "site.com.tr");
        caught(FilterReason.LINK, "site․com");                    // tek nokta lideri (NFKC)
        caught(FilterReason.LINK, "site．com");                    // tam genişlik nokta
        caught(FilterReason.LINK, "site(.)com");
        caught(FilterReason.LINK, "site[dot]com");
        caught(FilterReason.LINK, "bit.ly/abc");
        caught(FilterReason.CONTACT, "0 5 3 2 1 2 3 4 5 6 7");
        caught(FilterReason.CONTACT, "０５３２ １２３ ４５ ６７");          // tam genişlik rakam
        caught(FilterReason.CONTACT, "532 123 45 67");
        caught(FilterReason.CONTACT, "05321234567x");
        caught(FilterReason.CONTACT, "ali＠mail.com");                  // tam genişlik @
        caught(FilterReason.CONTACT, "ali (at) mail");
    }

    @Test
    void realProductReviewsAreNotFlagged() {
        String[] clean = {
                "Fiyatı 1.299,90 TL, 2 adet aldım",
                "500 gram paket 12 TL",
                "Kasım 2026'da aldım, 3,5 kg geldi",
                "Model: SM-A546E/DS 128 GB",
                "Boyut 120x60x75 cm, puanım 10/10",
                "Sakarya'dan Amasya elması geldi, SAKARYA ve AMASYA ürünleri harika",
                "Ambalajı açınca malzeme kaliteli göründü, ambalaj sağlam",
                "Telefon kılıfı 5 numara",
                "1 kg elma",
                "S M L XL bedenleri var",
                "A, B, C seçenekleri arasından seçtim",
                "Sipariş no 100012345 ile geldi",
                "Ürün 3 4 5 numara olarak geldi",
                "Sikke koleksiyonu için aldım",
                "Mükemmel!!!!!!!!!!",
                "Hiç beğenmedim. Aynı gün iade ettim.",
        };
        for (String text : clean) {
            assertEquals(Set.of(), check(text), "yanlış alarm: " + text);
        }
    }

    @Test
    void nullBlankAndInvisibleOnlyTextIsClean() {
        assertEquals(Set.of(), check(null));
        assertEquals(Set.of(), check(""));
        assertEquals(Set.of(), check(" \t\n "));
        assertEquals(Set.of(), check("​​​"));
    }

    /** Doğrulamanın sınırı 2000 karakter: kötü niyetli 2000 karakterlik girdiler hızlı kalmalı. */
    @Test
    void maliciousTwoThousandCharacterInputsStayFast() {
        String[] evil = {
                "a".repeat(2000), "a.".repeat(1000), "a@".repeat(1000), "a ".repeat(1000), "a-".repeat(1000),
                "1".repeat(2000), "s.".repeat(1000) + "1", "www".repeat(666), "😀".repeat(1000),
                "á".repeat(1000), "(at".repeat(666), "a@" + "a.".repeat(999), "0 ".repeat(1000),
        };
        for (String text : evil) {
            check(text); // ısınma
        }
        for (String text : evil) {
            long start = System.nanoTime();
            check(text);
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(millis < 300, "2000 karakter çok yavaş (" + millis + " ms): " + text.substring(0, 6));
        }
    }

    // ---------------------------------------------------------------- QA-HATA (kırmızı)

    /** QA-HATA: telefon ayırıcı listesinde alt çizgi ve virgül yok; en basit atlatma çalışıyor. */
    @Test
    void phoneWithUnderscoreOrCommaSeparatorsIsCaught() {
        caught(FilterReason.CONTACT, "Bana yazın 0532_123_45_67");
        caught(FilterReason.CONTACT, "Bana yazın 0532,123,45,67");
        caught(FilterReason.CONTACT, "Bana yazın 0532*123*45*67");
    }

    /**
     * QA-HATA (yanlış alarm): nokta sonrası boşluk unutulunca Türkçe kelime alan adı uzantısı sanılıyor.
     * "net" ve "biz" çok sık kullanılan Türkçe kelimeler.
     */
    @Test
    void missingSpaceAfterSentenceEndIsNotALink() {
        notCaught(FilterReason.LINK, "Kargo hızlıydı.Net olarak söylüyorum çok iyi");
        notCaught(FilterReason.LINK, "Aldık.Biz çok memnunuz");
        notCaught(FilterReason.LINK, "Ürün güzel.Site üzerinden takip ettim");
    }

    /**
     * QA-HATA (yanlış alarm): ayırıcılar boşluk dahil silinince tarih aralığı ve yıl listesi 10+ rakam olup
     * "telefon" sayılıyor.
     */
    @Test
    void dateRangesAndYearListsAreNotPhoneNumbers() {
        notCaught(FilterReason.CONTACT, "12.05.2024 - 20.05.2024 arası kullandım");
        notCaught(FilterReason.CONTACT, "2023 2024 2025 yıllarında aldım");
        notCaught(FilterReason.CONTACT, "1000 2000 3000 TL arası fiyatlar var");
    }

    /** QA-HATA: Telegram ("t.me/...") ve sık kısa alan adları (.me, .co) bağlantı sayılmıyor. */
    @Test
    void telegramAndCommonShortDomainsAreLinks() {
        caught(FilterReason.LINK, "Daha ucuzu için t.me/ucuzmeyve");
        caught(FilterReason.LINK, "Daha ucuzu için ucuzmeyve.me");
        caught(FilterReason.LINK, "Daha ucuzu için ucuzmeyve.co");
    }

    /** QA-HATA (düşük): Kiril harfleri Latin harfiyle birebir aynı görünüyor; kelime filtresi atlanıyor. */
    @Test
    void cyrillicLookalikeLettersAreCaught() {
        caught(FilterReason.PROFANITY, "Satıcı сalak");            // Kiril с
        caught(FilterReason.PROFANITY, "Satıcı ѕаlаk");  // Kiril ѕ а
        caught(FilterReason.PROFANITY, "Satıcı аptаl");       // Kiril а
    }

    /**
     * QA-HATA (performans): bağlantı ve e-posta desenleri her başlangıç noktasından yeniden deniyor (karesel).
     * 16 KB'lık gövde (gövde sınırının izin verdiği en büyük metin) saniyeler sürüyor; filtre uzunluk
     * doğrulamasından önce ya da başka bir metinde çağrılırsa CPU tüketimi saldırısına açık.
     */
    @Test
    void sixteenKilobyteInputIsCheckedQuickly() {
        String text = "a".repeat(16_000);
        check(text);
        long start = System.nanoTime();
        check(text);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < 300, "16 000 karakter " + millis + " ms sürdü");
    }
}
