package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: görünen isim (KVKK, kriter 12–16). Sansürlü/baş harf çıktısından ad geri çıkarılamamalı, "null"
 * görünmemeli ve sonuç display_name sütununa (VARCHAR 130) sığmalı. Profilde ad ve soyad en çok 60 karakter
 * (V10).
 * <p>
 * Kabul edilebilir sayılan: MASKED kelime başına harf sayısını gösterir (kriter 12'nin tanımı);
 * tek harfli kelimede (ya da tek karakterli Çince ad "李 王") sansürlü çıktı adın kendisidir.
 */
class DisplayNamesQaTest {
    private static final int DISPLAY_NAME_COLUMN = 130;

    private static String text(String first, String last, NameDisplay mode) {
        return DisplayNames.compute(first, last, mode).text();
    }

    @Test
    void hyphenApostropheAndEmojiNamesRevealOnlyInitials() {
        assertEquals("A****** O*****", text("Ayşe-Nur", "O'Brien", NameDisplay.MASKED));
        assertEquals("A. O.", text("Ayşe-Nur", "O'Brien", NameDisplay.INITIALS));
        assertEquals("B**** G**", text("Berke 😀", "Güz", NameDisplay.MASKED));
        assertEquals("İ***** I****", text("İsmail", "ılgaz", NameDisplay.MASKED));
    }

    @Test
    void maskedAndInitialsNeverContainAnyLetterButTheInitials() {
        String[][] names = {{"Berke", "Güz"}, {"Ayşe Nur", "Kaya-Demir"}, {"Çağla", "Öztürk"},
                {"​Ali", "Veli"}, {"Ali ", "Veli"}, {"x".repeat(60), "y".repeat(60)}};
        for (String[] name : names) {
            for (NameDisplay mode : new NameDisplay[]{NameDisplay.MASKED, NameDisplay.INITIALS}) {
                String shown = text(name[0], name[1], mode);
                long letters = shown.codePoints().filter(Character::isLetter).count();
                long words = shown.split(" ").length;
                assertEquals(words, letters, "baş harften fazla harf sızdı: " + shown);
                assertFalse(shown.contains("null"), shown);
            }
        }
    }

    /** QA-HATA: 60 karakterlik ad/soyad çok kelimeli ise INITIALS çıktısı 130 karakteri aşıyor (DB 500). */
    @Test
    void everyModeFitsTheDisplayNameColumnForMaximumProfileNames() {
        String manyWords = "a b c d e f g h i j k l m n o p q r s t u v w x y z a b c d"; // 59 karakter, 30 kelime
        for (NameDisplay mode : new NameDisplay[]{NameDisplay.FULL, NameDisplay.MASKED, NameDisplay.INITIALS}) {
            String shown = text(manyWords, manyWords, mode);
            int length = shown.codePointCount(0, shown.length());
            assertTrue(length <= DISPLAY_NAME_COLUMN, mode + " " + length + " karakter: display_name sütununa sığmıyor");
        }
    }

    /**
     * QA-HATA (düşük): FULL isim profildeki yön kontrol/sıfır genişlikli karakterleri olduğu gibi taşıyor.
     * Yorum metnindeki temizlik (kriter 51) görünen isme uygulanmıyor; "Ali‮ilev" mağazada ters akar.
     */
    @Test
    void fullNameCarriesNoBidiOrZeroWidthCharacters() {
        String shown = text("Ali‮ilev", "​Veli", NameDisplay.FULL);
        assertFalse(shown.codePoints().anyMatch(cp -> Character.getType(cp) == Character.FORMAT),
                "görünen isimde biçim karakteri kaldı: " + shown.codePoints().mapToObj(Integer::toHexString).toList());
    }
}
