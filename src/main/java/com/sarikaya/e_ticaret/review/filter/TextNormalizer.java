package com.sarikaya.e_ticaret.review.filter;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Yorum filtresi için metin normalleştirme. Saklanan metni değiştirmez (yalnızca stripInvisible saklamaya
 * yöneliktir); diğer biçimler yalnızca eşleştirme içindir.
 * <ul>
 *   <li>{@link #stripInvisible}: saklamadan önce görünmez yön, sıfır genişlikli, etiket ve fazla varyasyon
 *       seçicisi karakterlerini siler.</li>
 *   <li>{@link #basic}: bağlantı, telefon, e-posta ve biçim kuralları için; rakam ve noktalama korunur.</li>
 *   <li>{@link #basicKeepCase}: {@link #basic} gibi ama harf büyüklüğü korunur (cümle sonu ile alan adını
 *       ayırmak için).</li>
 *   <li>{@link #forWords}: küfür listesi için; kılık değiştirmeleri geri alır.</li>
 *   <li>{@link #forExactWords}: EXACT terimler için; {@link #forWords} gibi ama ç, ş, ğ, ö, ü korunur.</li>
 * </ul>
 */
public final class TextNormalizer {
    private static final Locale TURKISH = Locale.forLanguageTag("tr");

    /**
     * Saklanan metinden silinenler: yön işaretleri/gömme/geçersiz kılma/yalıtma, sıfır genişlikli boşluk ve
     * birleştirmeyen, kelime birleştirici ve görünmez işlemler, BOM, yumuşak tire, Arapça harf işareti,
     * Moğolca ünlü ayırıcı, etiket karakterleri (U+E0000–E007F; görünmez ASCII taşıyabilir) ve ek düzlem
     * varyasyon seçicileri (U+E0100–E01EF). ZWJ (U+200D) emoji için korunur. Etiket karakterleri silindiği için
     * İskoçya/Galler gibi etiketli bayrak emojileri düz siyah bayrağa döner (bilinçli tercih).
     */
    private static final Pattern INVISIBLE = Pattern.compile(
            "[\\u200B\\u200C\\u200E\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u2069\\uFEFF\\u00AD\\u061C\\u180E"
                    + "\\x{E0000}-\\x{E007F}\\x{E0100}-\\x{E01EF}]");
    /**
     * Art arda gelen varyasyon seçicilerinden (U+FE00–FE0F) yalnızca ilki kalır: emoji sunumu (❤️) için bir
     * seçici yeterlidir, art arda seçiciler gizli veri taşımak için kullanılabilir.
     */
    private static final Pattern REPEATED_SELECTORS = Pattern.compile("([\\uFE00-\\uFE0F])[\\uFE00-\\uFE0F]+");
    /** Eşleştirmede silinenler: tüm biçim karakterleri (Cf), ZWJ ve etiket karakterleri dahil. */
    private static final Pattern FORMAT_CHARS = Pattern.compile("\\p{Cf}");
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{Mn}");
    /** En az üç tek harf, aralarında 1–3 harf/rakam olmayan ayırıcı (boşluk, nokta, tire...): "s.a.l.a.k".
     * Tekrar geri dönmez (possessive): ayırıcı ve harf ayrık olduğundan sonuç aynıdır, yığın kullanılmaz. */
    static final Pattern SPACED_LETTERS = Pattern.compile(
            "(?<![\\p{L}\\p{N}])\\p{L}(?![\\p{L}\\p{N}])(?:[^\\p{L}\\p{N}\\n]{1,3}+\\p{L}(?![\\p{L}\\p{N}])){2,}+");
    private static final Pattern NON_LETTERS = Pattern.compile("[^\\p{L}]+");
    private static final Pattern REPEATED_LETTERS = Pattern.compile("(\\p{L})\\1+");
    private static final Pattern TERM = Pattern.compile("[a-z]{2,50}");
    private static final Pattern EXACT_TERM = Pattern.compile("[a-zçğöşü]{2,50}");

    /**
     * Latin harfe çok benzeyen Kiril ve Yunan harfleri (büyük ve küçük) Latin karşılığına indirilir.
     * Çoğu görünüşe göre eşlenir (Kiril р → p, Kiril в → b). İstisnalar okunuşa göre: Kiril с/С → s
     * (Kiril alfabesindeki "s" harfidir; "сalak" ve "салак" böylece "salak" olur) ve л/Л → l. Yalnızca
     * eşleştirme biçimlerinde uygulanır, saklanan metne dokunmaz.
     */
    private static final Map<Character, Character> LOOKALIKES = lookalikes(
            // Kiril küçük
            "аa", "вb", "еe", "кk", "мm", "нh", "оo", "рp", "сs", "тt", "уy", "хx", "ѕs", "іi", "јj", "ԁd", "һh",
            "ӏl", "ԛq", "ԝw", "ёe", "їi", "лl",
            // Kiril büyük
            "АA", "ВB", "ЕE", "КK", "МM", "НH", "ОO", "РP", "СS", "ТT", "УY", "ХX", "ЅS", "ІI", "ЈJ", "ԀD", "ҺH",
            "ӀI", "ԚQ", "ԜW", "ЁE", "ЇI", "ЛL",
            // Yunan küçük
            "αa", "βb", "εe", "ιi", "κk", "νv", "οo", "ρp", "τt", "υu", "χx",
            // Yunan büyük
            "ΑA", "ΒB", "ΕE", "ΖZ", "ΗH", "ΙI", "ΚK", "ΜM", "ΝN", "ΟO", "ΡP", "ΤT", "ΥY", "ΧX");

    private TextNormalizer() {
    }

    /**
     * Saklamadan önce görünmez karakterleri siler (metin ters akıtılamaz, kelime görünmez karakterle
     * bölünemez, görünmez metin taşınamaz). Diğer her şey aynen kalır. null için null.
     */
    public static String stripInvisible(String text) {
        if (text == null) {
            return null;
        }
        String stripped = INVISIBLE.matcher(text).replaceAll("");
        return REPEATED_SELECTORS.matcher(stripped).replaceAll("$1");
    }

    /**
     * NFKC (tam genişlikli/süslü harfler düz harfe), biçim karakterleri silinir, benzer Kiril/Yunan harfler
     * Latin'e, Türkçe küçük harf, Türkçe ve diğer aksanlı harfler düz harfe (ş→s, ğ→g, ü→u, ö→o, ç→c, ı→i,
     * â→a). Rakamlar ve noktalama korunur. null için boş metin.
     */
    public static String basic(String text) {
        return stripMarks(prepare(text).toLowerCase(TURKISH).replace('ı', 'i'));
    }

    /** {@link #basic} ile aynı ama küçük harfe çevrilmez (ı→i ve İ→I yine yapılır). */
    public static String basicKeepCase(String text) {
        return stripMarks(prepare(text).replace('ı', 'i').replace('İ', 'I'));
    }

    /**
     * Küfür listesiyle eşleştirme biçimi: {@link #basic} + leet harfleri (0→o, 1→i, 3→e, 4→a, 5→s, @→a,
     * $→s) + aralarına ayırıcı konmuş en az üç tek harfin birleştirilmesi ("s.a.l.a.k" → "salak") + art arda
     * tekrar eden harflerin teke indirilmesi ("salaaak" → "salak").
     */
    public static String forWords(String text) {
        return disguiseUndone(basic(text));
    }

    /**
     * EXACT terimlerin eşleştirme biçimi: {@link #forWords} gibi ama ç, ş, ğ, ö, ü korunur (yalnızca ı→i,
     * çünkü Türkçe olmayan klavyede "PIÇ" yazılır).
     */
    public static String forExactWords(String text) {
        String s = prepare(text).toLowerCase(TURKISH).replace('ı', 'i');
        return disguiseUndone(Normalizer.normalize(s, Normalizer.Form.NFC));
    }

    /** {@link #forWords} biçiminin kelimeleri (harf olmayan her şey ayırıcıdır). */
    static String[] words(String forWordsText) {
        return NON_LETTERS.split(forWordsText.strip());
    }

    /**
     * WORD ve PREFIX terimlerinin eşleştirme biçimi: {@link #forWords} sonucu tek bir kelime ve yalnızca a–z
     * harflerinden (2–50) oluşmalı; değilse null (bu kelime listeye eklenemez).
     */
    public static String normalizeTerm(String term) {
        return normalizeTerm(term, MatchType.WORD);
    }

    /**
     * Terimin eşleştirme biçimi; terim yalnızca Latin harfli tek kelime olmalı, değilse null. EXACT için
     * {@link #forExactWords} (a–z ve ç, ğ, ö, ş, ü), diğerleri için {@link #forWords} (a–z).
     */
    public static String normalizeTerm(String term, MatchType type) {
        if (term == null || term.codePoints().filter(Character::isLetter)
                .anyMatch(cp -> Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN)) {
            return null;
        }
        if (type == MatchType.EXACT) {
            String normalized = forExactWords(term).strip();
            return EXACT_TERM.matcher(normalized).matches() ? normalized : null;
        }
        String normalized = forWords(term).strip();
        return TERM.matcher(normalized).matches() ? normalized : null;
    }

    /** NFKC, biçim karakterlerini silme ve benzer harfleri Latin'e indirme. */
    private static String prepare(String text) {
        if (text == null) {
            return "";
        }
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC);
        s = FORMAT_CHARS.matcher(s).replaceAll("");
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            out.append(LOOKALIKES.getOrDefault(c, c));
        }
        return out.toString();
    }

    private static String stripMarks(String s) {
        String noMarks = COMBINING_MARKS.matcher(Normalizer.normalize(s, Normalizer.Form.NFD)).replaceAll("");
        return Normalizer.normalize(noMarks, Normalizer.Form.NFC);
    }

    private static String disguiseUndone(String s) {
        Matcher spaced = SPACED_LETTERS.matcher(leet(s));
        StringBuilder joined = new StringBuilder();
        while (spaced.find()) {
            spaced.appendReplacement(joined, Matcher.quoteReplacement(spaced.group().replaceAll("[^\\p{L}]", "")));
        }
        spaced.appendTail(joined);
        return REPEATED_LETTERS.matcher(joined).replaceAll("$1");
    }

    private static String leet(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            out.append(switch (c) {
                case '0' -> 'o';
                case '1' -> 'i';
                case '3' -> 'e';
                case '4', '@' -> 'a';
                case '5', '$' -> 's';
                default -> c;
            });
        }
        return out.toString();
    }

    private static Map<Character, Character> lookalikes(String... pairs) {
        Map<Character, Character> map = new java.util.HashMap<>();
        for (String pair : pairs) {
            map.put(pair.charAt(0), pair.charAt(1));
        }
        return Map.copyOf(map);
    }
}
