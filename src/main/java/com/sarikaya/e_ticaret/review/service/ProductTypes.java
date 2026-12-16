package com.sarikaya.e_ticaret.review.service;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Ürün türü (sahip kararı 2026-12-11): yorum konularının ürüne uyup uymadığını anlamak için.
 * <p>
 * Sıra (adım 15, bkz. Claude outputs/urun-turu-baglama-tasarim-2026-12-16.md): admin'in ürüne seçtiği tür >
 * kategoriler (üst kategoriler dahil; her kategori için admin seçimi, yoksa adından sözlükle) > yapay zekânın ürün
 * adından tahmini > belirsiz (boş küme). Kategori türü saklanmaz, her istekte hesaplanır. Aynı sözlük
 * konuların {@code product_types} yazısına da uygulanır (ör. "telefon, elektronik" → elektronik). Sözlükte
 * olmayan ad tür vermez: türü bilinmeyen ürün ve türü bilinmeyen konu "genel" sayılır, yani hiçbir şey gizlenmez ve
 * hiçbir yorum işaretlenmez (yanlış gizlemektense göstermek).
 * <p>
 */
@Component
public class ProductTypes {
    /**
     * Kelime → tür. Kelimeler Türkçe harfleri sadeleştirilmiş küçük harftir (bkz. {@link #normalize}). Eşleşme: tam
     * kelime; 5+ harfte kelime başı ("meyveler"); 6+ harfte boşluksuz ad içinde ("beyaz eşya" → beyazesya).
     * Fazladan tür güvenli yöndür (daha az gizleme/çekme); "Kahve Makinesi" hem gıda hem elektronik olur.
     */
    private static final Map<String, String> WORDS = words(List.of(
            List.of("gida", "gida meyve sebze manav peynir yogurt sut kuruyemis meze sarkuteri et tavuk balik ekmek "
                    + "icecek kahve cay seker sekerleme cikolata atistirmalik bakliyat bal recel zeytin kahvalti "
                    + "baharat makarna konserve takviye vitamin"),
            List.of("elektronik", "elektronik telefon cep bilgisayar laptop tablet kulaklik televizyon kamera cihaz "
                    + "hoparlor sarj makine konsol"),
            List.of("beyaz esya", "beyazesya buzdolabi camasirmakine bulasikmakine"),
            List.of("giyim", "giyim elbise tisort gomlek pantolon etek mont ceket kazak sweatshirt esofman"),
            List.of("ayakkabi", "ayakkabi bot sneaker terlik cizme sandalet"),
            List.of("canta/aksesuar", "canta aksesuar cuzdan taki"),
            List.of("kozmetik", "kozmetik parfum makyaj cilt"),
            List.of("temizlik", "temizlik deterjan"),
            List.of("ev", "ev mutfak dekorasyon tekstil banyo aydinlatma"),
            List.of("mobilya", "mobilya"),
            List.of("kitap", "kitap kitabi"),
            List.of("kirtasiye", "kirtasiye defter kalem"),
            List.of("oyuncak", "oyuncak oyun"),
            List.of("bebek", "bebek"),
            List.of("saglik", "ilac saglik medikal"),
            List.of("alet", "alet hirdavat yedek")));

    /** Türün nereden geldiği. NONE: tür bilinmiyor ("Türü belirsiz"). */
    public enum Source { ADMIN, CATEGORY, AI, NONE }

    /** Ürünün türü ve kaynağı. confidence yalnızca AI'da dolu. */
    public record Resolution(Set<String> types, Source source, Float confidence) {
    }

    /** Admin panelinde seçilebilen 16 tür: anahtar (saklanan değer) ve görünen ad. */
    public record TypeOption(String key, String label) {
    }

    public static final List<TypeOption> OPTIONS = List.of(
            new TypeOption("gida", "Gıda"), new TypeOption("elektronik", "Elektronik"),
            new TypeOption("beyaz esya", "Beyaz eşya"), new TypeOption("giyim", "Giyim"),
            new TypeOption("ayakkabi", "Ayakkabı"), new TypeOption("canta/aksesuar", "Çanta / aksesuar"),
            new TypeOption("kozmetik", "Kozmetik"), new TypeOption("temizlik", "Temizlik"),
            new TypeOption("ev", "Ev"), new TypeOption("mobilya", "Mobilya"), new TypeOption("kitap", "Kitap"),
            new TypeOption("kirtasiye", "Kırtasiye"), new TypeOption("oyuncak", "Oyuncak / oyun"),
            new TypeOption("bebek", "Bebek"), new TypeOption("saglik", "Sağlık"),
            new TypeOption("alet", "Alet / yedek parça"));

    private static final Set<String> KEYS = OPTIONS.stream().map(TypeOption::key)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    private static final String PRODUCT_SQL = """
            SELECT product_type, product_type_source, product_type_confidence FROM products WHERE id = :productId""";

    private static final String CATEGORIES_SQL = """
            WITH RECURSIVE cats(id) AS (
                SELECT category_id FROM product_categories WHERE product_id = :productId
                UNION
                SELECT cp.parent_id FROM category_parents cp JOIN cats ON cats.id = cp.category_id)
            SELECT c.name, c.product_type FROM categories c JOIN cats ON cats.id = c.id""";

    private final NamedParameterJdbcTemplate jdbc;

    public ProductTypes(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Ürünün türleri. Boşsa tür bilinmiyor (hiçbir konu gizlenmez, hiçbir yorum işaretlenmez). */
    public Set<String> ofProduct(long productId) {
        return resolve(productId).types();
    }

    /** Türü sırayla bulur: admin > kategori > yapay zekâ > belirsiz. Ürün yoksa NONE. */
    public Resolution resolve(long productId) {
        MapSqlParameterSource params = new MapSqlParameterSource("productId", productId);
        List<Map<String, Object>> rows = jdbc.queryForList(PRODUCT_SQL, params);
        Map<String, Object> product = rows.isEmpty() ? Map.of() : rows.get(0);
        String own = (String) product.get("product_type");
        String source = (String) product.get("product_type_source");
        if ("ADMIN".equals(source) && own != null) {
            return new Resolution(Set.of(own), Source.ADMIN, null);
        }
        Set<String> fromCategories = new LinkedHashSet<>();
        for (Map<String, Object> c : jdbc.queryForList(CATEGORIES_SQL, params)) {
            String chosen = (String) c.get("product_type");
            if (chosen != null) {
                fromCategories.add(chosen);
            } else {
                fromCategories.addAll(of((String) c.get("name")));
            }
        }
        if (!fromCategories.isEmpty()) {
            return new Resolution(Set.copyOf(fromCategories), Source.CATEGORY, null);
        }
        if ("AI".equals(source) && own != null) {
            Number confidence = (Number) product.get("product_type_confidence");
            return new Resolution(Set.of(own), Source.AI, confidence == null ? null : confidence.floatValue());
        }
        return new Resolution(Set.of(), Source.NONE, null);
    }

    /** Admin'in seçebileceği bir tür anahtarı mı. */
    public static boolean isKey(String key) {
        return key != null && KEYS.contains(key);
    }

    /** Bir ad ya da virgüllü liste için türler. "ev tekstili" → ev; "çocuk kitabı" → kitap; bilinmeyen → boş. */
    public static Set<String> of(String text) {
        Set<String> types = new LinkedHashSet<>();
        if (text == null) {
            return types;
        }
        for (String part : text.split(",")) {
            String normalized = normalize(part);
            List<String> tokens = Arrays.stream(normalized.split("[^a-z]+")).filter(t -> !t.isEmpty()).toList();
            String joined = String.join("", tokens);
            WORDS.forEach((word, type) -> {
                boolean hit = tokens.stream().anyMatch(t -> t.equals(word) || (word.length() >= 5 && t.startsWith(word)))
                        || (word.length() >= 6 && joined.contains(word));
                if (hit) {
                    types.add(type);
                }
            });
        }
        return types;
    }

    /** Konu bu ürüne uyar mı: konu genelse ya da ürünün türü bilinmiyorsa evet. */
    public static boolean fits(Set<String> productTypes, String topicTypes) {
        Set<String> topic = of(topicTypes);
        return productTypes.isEmpty() || topic.isEmpty() || topic.stream().anyMatch(productTypes::contains);
    }

    /**
     * Yorum ürünle ilgisiz mi: ürünün türü biliniyor, yorumun en az bir konusu var ve konularının hiçbiri ürüne
     * uymuyor (genel bir konu varsa ilgili sayılır).
     */
    public static boolean offProduct(Set<String> productTypes, List<String> reviewTopicTypes) {
        return !productTypes.isEmpty() && !reviewTopicTypes.isEmpty()
                && reviewTopicTypes.stream().noneMatch(t -> fits(productTypes, t));
    }

    static String normalize(String text) {
        String lower = text.toLowerCase(Locale.forLanguageTag("tr")).replace('ı', 'i');
        return Normalizer.normalize(lower, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
    }

    /** Her türün boşlukla ayrılmış kelimeleri → kelime başına bir girdi. */
    private static Map<String, String> words(List<List<String>> types) {
        Map<String, String> out = new java.util.HashMap<>();
        for (List<String> type : types) {
            for (String word : type.get(1).split(" ")) {
                out.put(word, type.get(0));
            }
        }
        return Map.copyOf(out);
    }
}
