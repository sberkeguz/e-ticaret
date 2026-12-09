package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.filter.ReviewContentFilter;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Görünen isim her üç seçenekte de filtreden geçer; sıradan adların maskesi ve baş harfleri takılmaz. */
@IntegrationTest
class DisplayNameFilterTest {
    private static final String TEXT = "Güzel ürün, tavsiye ederim";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private ReviewService service;
    @Autowired private ReviewContentFilter filter;

    private ReviewTestData data;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    /** Harf harf yazılmış profil adı maskede ve baş harflerde de okunur. */
    @ParameterizedTest
    @EnumSource(value = NameDisplay.class, names = {"FULL", "MASKED", "INITIALS"})
    void spelledOutProfanityIsHeldInEveryMode(NameDisplay mode) {
        assertTrue(!filter.check("o r o s p u").isEmpty(), "ön koşul");
        assertEquals("IN_REVIEW", status("O R O", "S P U", mode));
        assertEquals("IN_REVIEW", status("A", "M K", mode));
    }

    @Test
    void longWordsWhoseInitialsSpellProfanityAreHeld() {
        assertEquals("IN_REVIEW", status("Ozan Rıza Orhan", "Sel Pek Uz", NameDisplay.INITIALS));
        assertEquals("IN_REVIEW", status("Ozan Rıza Orhan", "Sel Pek Uz", NameDisplay.MASKED));
    }

    @ParameterizedTest
    @CsvSource({"Ahmet,Yılmaz", "Selin İrem,Kaya", "Ali Mert,Koç", "Ayşe,Özgür Şahin", "Abdurrahmanoğullarından,Kara",
            "Ali,K", "Ömer Can,Demir", "Perihan İpek,Çelik"})
    void ordinaryNamesArePublished(String first, String last) {
        for (NameDisplay mode : List.of(NameDisplay.MASKED, NameDisplay.INITIALS)) {
            assertEquals("PUBLISHED", status(first, last, mode), first + " " + last + " " + mode);
        }
    }

    /** Baş harflerin bütün iki ve üç harfli birleşimleri (sıradan ad + soyad) gerçek kelime listesiyle temiz. */
    @Test
    void noTwoOrThreeWordNameIsFlagged() {
        String letters = "ABCÇDEFGHIİJKLMNOÖPRSŞTUÜVYZ";
        List<String> flagged = new ArrayList<>();
        for (int a = 0; a < letters.length(); a++) {
            for (int b = 0; b < letters.length(); b++) {
                check(flagged, letters.charAt(a) + "xyz", letters.charAt(b) + "xy");
                for (int c = 0; c < letters.length(); c++) {
                    check(flagged, letters.charAt(a) + "xyz " + letters.charAt(b) + "x", letters.charAt(c) + "xyzxyzxyzxyzxyz");
                }
            }
        }
        assertEquals(List.of(), flagged);
    }

    private void check(List<String> flagged, String first, String last) {
        for (NameDisplay mode : List.of(NameDisplay.MASKED, NameDisplay.INITIALS)) {
            DisplayNames.Result name = DisplayNames.compute(first, last, mode);
            if (!filter.check(DisplayNames.filterText(first, last, name)).isEmpty()) {
                flagged.add(name.text());
            }
        }
    }

    /** İsimdeki kesin küfür (orospu, amk kesin listede) otomatik ret yapmaz; sebep PROFANITY olur, yönetici karar verir. */
    @Test
    void severeWordInNameIsHeldNotAutoRejected() {
        assertEquals("IN_REVIEW", status("O R O", "S P U", NameDisplay.FULL));
        assertEquals("PROFANITY", jdbc.queryForObject(
                "SELECT filter_reasons FROM product_reviews ORDER BY id DESC LIMIT 1", String.class));
        assertEquals(null, jdbc.queryForObject(
                "SELECT reject_reasons FROM product_reviews ORDER BY id DESC LIMIT 1", String.class));
    }

    private String status(String first, String last, NameDisplay mode) {
        long product = data.product();
        User user = users.findById(data.user(first, last)).orElseThrow();
        long id = data.review(product, user.getId(), 5, TEXT, "PUBLISHED");
        service.update(user, id, new ReviewInput(4, TEXT, mode));
        return jdbc.queryForObject("SELECT status FROM product_reviews WHERE id = ?", String.class, id);
    }
}
