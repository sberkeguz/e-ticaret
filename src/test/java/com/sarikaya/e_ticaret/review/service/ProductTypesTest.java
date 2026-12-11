package com.sarikaya.e_ticaret.review.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Kategori adı ve konu türü yazısından ürün türü (sahip kararı 2026-12-11). */
class ProductTypesTest {

    @Test
    void siteCategoriesGetTheRightType() {
        for (String food : List.of("meyve", "sebze", "ithal_meyve", "ithal_sebze", "manav", "yerli_ meyve",
                "yerli_sebze", "süt_ürünleri", "peynir", "yoğurt", "kuruyemiş")) {
            assertEquals(Set.of("gida"), ProductTypes.of(food), food);
        }
        assertEquals(Set.of("elektronik"), ProductTypes.of("Elektronik"));
        assertEquals(Set.of("elektronik"), ProductTypes.of("Telefon"));
        assertEquals(Set.of("elektronik"), ProductTypes.of("Cep Telefonu"));
        assertEquals(Set.of(), ProductTypes.of("ithal")); // tek başına tür vermez
        // Müdür bulgusu: yanlış eşleşmeler
        assertEquals(Set.of(), ProductTypes.of("Ünlü Markalar"));
        assertEquals(Set.of(), ProductTypes.of("Romantik"));
        assertEquals(Set.of(), ProductTypes.of("İç Çamaşırı"));
        assertTrue(ProductTypes.of("Çamaşır Makineleri").contains("beyaz esya"));
        assertEquals(Set.of("gida", "elektronik"), ProductTypes.of("Kahve Makinesi"));
        assertTrue(ProductTypes.of("Oyun Konsolu").contains("elektronik"));
    }

    @Test
    void topicTypeTextsMapToTheSameTypes() {
        assertEquals(Set.of("gida"), ProductTypes.of("gıda"));
        assertEquals(Set.of("elektronik"), ProductTypes.of("telefon, elektronik"));
        assertEquals(Set.of("giyim", "ev"), ProductTypes.of("giyim, ev tekstili"));
        assertEquals(Set.of("kitap", "oyuncak", "bebek"), ProductTypes.of("oyuncak, bebek, çocuk kitabı"));
        assertEquals(Set.of("kozmetik", "temizlik"), ProductTypes.of("kozmetik, temizlik, parfüm"));
        assertEquals(Set.of("alet"), ProductTypes.of("yedek parça"));
        assertEquals(Set.of("beyaz esya"), ProductTypes.of("beyaz eşya"));
        assertEquals(Set.of(), ProductTypes.of(null));
        assertEquals(Set.of(), ProductTypes.of("uzay gemisi")); // bilinmeyen tür: genel sayılır
    }

    @Test
    void topicFitsProductOrIsGeneral() {
        Set<String> phone = Set.of("elektronik");
        assertFalse(ProductTypes.fits(phone, "gıda"));                  // Lezzet
        assertTrue(ProductTypes.fits(phone, "elektronik"));             // Pil/Şarj
        assertTrue(ProductTypes.fits(phone, "telefon, elektronik"));    // Kamera
        assertTrue(ProductTypes.fits(phone, null));                     // Kalite (genel)
        assertTrue(ProductTypes.fits(phone, "uzay gemisi"));            // bilinmeyen tür: genel
        assertTrue(ProductTypes.fits(Set.of(), "gıda"));                // ürünün türü bilinmiyor: gizleme yok
    }

    @Test
    void liveSensoryTopicsFitFoodAfterV42() {
        // V42 sonrası canlı konu türleri: gıda yorumunda koku/mevsim, telefonda renk "ilgisiz" sayılmaz.
        Set<String> food = Set.of("gida");
        assertTrue(ProductTypes.fits(food, "kozmetik, temizlik, parfüm, gıda")); // Koku
        assertTrue(ProductTypes.fits(food, "giyim, ayakkabı, gıda"));            // Mevsime Uygunluk
        assertTrue(ProductTypes.fits(food, null));                              // Renk, Yaş Uygunluğu: genel
        assertTrue(ProductTypes.fits(Set.of("elektronik"), null));
        assertFalse(ProductTypes.fits(food, "giyim, ev tekstili"));             // Kumaş/Doku gıdada yok
    }

    @Test
    void offProductOnlyWhenEveryTopicIsForAnotherType() {
        Set<String> phone = Set.of("elektronik");
        assertTrue(ProductTypes.offProduct(phone, List.of("gıda")));
        assertTrue(ProductTypes.offProduct(phone, List.of("gıda", "giyim, ayakkabı")));
        assertFalse(ProductTypes.offProduct(phone, java.util.Arrays.asList("gıda", null)));  // genel konu var
        assertFalse(ProductTypes.offProduct(phone, List.of("gıda", "elektronik")));
        assertFalse(ProductTypes.offProduct(phone, List.of()));         // konu yok
        assertFalse(ProductTypes.offProduct(Set.of(), List.of("gıda"))); // ürünün türü bilinmiyor
    }
}
