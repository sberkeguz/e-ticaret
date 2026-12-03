package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.filter.TextNormalizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Yorumda görünen ismi hesaplar (KVKK). Sonuç yorum kaydedilirken bir kez hesaplanıp saklanır; mağazaya
 * yalnızca bu metin gider, ad/soyad hiç gitmez.
 * <ul>
 *   <li>FULL: "Berke Güz" (boşluklar sadeleşir). Ad ya da soyad boşsa seçilemez.</li>
 *   <li>MASKED: her kelimenin ilk harfi, ardından kalan harf sayısı kadar yıldız ("B**** G**").</li>
 *   <li>INITIALS: her kelimenin ilk harfi ve nokta ("B. G.").</li>
 *   <li>Ad ve soyadda hiç harf yoksa seçim ne olursa olsun ANON: "Mağaza müşterisi".</li>
 * </ul>
 * Harfler kod noktası olarak sayılır; harf olmayan karakterler (tire, kesme) yıldıza da baş harfe de katılmaz.
 * Baş harf Türkçe kurala göre büyütülür ("ışık" → "I", "iğde" → "İ"). Ad ve soyaddaki görünmez yön/sıfır
 * genişlikli/etiket karakterleri silinir. Sonuç en çok {@link #MAX_LENGTH} karakterdir (gerekirse "…").
 */
public final class DisplayNames {
    public static final String ANONYMOUS = "Mağaza müşterisi";
    public static final int MAX_LENGTH = 130;
    private static final Locale TURKISH = Locale.forLanguageTag("tr");

    private DisplayNames() {
    }

    public record Result(String text, NameDisplay mode) {
    }

    /** Formda canlı önizleme için üç seçenek. full, ad ya da soyad boşsa null'dır. */
    public record Options(String full, String masked, String initials) {
    }

    public static Result compute(String firstName, String lastName, NameDisplay requested) {
        if (requested == null || requested == NameDisplay.ANON) {
            throw new BadRequestException("Görünen isim seçeneği geçersiz.");
        }
        List<String> first = words(firstName);
        List<String> last = words(lastName);
        if (requested == NameDisplay.FULL) {
            if (first.isEmpty() || last.isEmpty()) {
                throw new BadRequestException("Tam isim için profilinizde ad ve soyad dolu olmalıdır.");
            }
            return new Result(join(first, last), NameDisplay.FULL);
        }
        List<String> all = new ArrayList<>(first);
        all.addAll(last);
        if (all.isEmpty()) {
            return new Result(ANONYMOUS, NameDisplay.ANON);
        }
        List<String> parts = new ArrayList<>();
        for (String word : all) {
            parts.add(requested == NameDisplay.MASKED ? mask(word) : initial(word) + ".");
        }
        return new Result(fit(parts), requested);
    }

    /**
     * Görünen ismin içerik filtresine verilecek biçimi. FULL: ismin kendisi. MASKED/INITIALS: yıldızlar atılır (uzun
     * soyadın yıldızları "tekrarlanan karakter" sayılmasın). En çok üç kelimelik sıradan adda (en az bir kelime birden
     * çok harfli) baş harfler ayrı satırlara konur ki "S. İ. K." gibi rastlantılar kelime olarak birleştirilmesin;
     * daha uzun ya da bütünüyle tek harflerden oluşan ad birleştirilerek denetlenir.
     */
    static String filterText(String firstName, String lastName, Result name) {
        if (name.mode() != NameDisplay.MASKED && name.mode() != NameDisplay.INITIALS) {
            return name.text();
        }
        List<String> all = new ArrayList<>(words(firstName));
        all.addAll(words(lastName));
        boolean spelledOut = all.stream()
                .allMatch(word -> word.codePoints().filter(Character::isLetter).count() == 1);
        String text = name.text().replace("*", "");
        return all.size() > 3 || spelledOut ? text : text.replace(' ', '\n');
    }

    public static Options options(String firstName, String lastName) {
        List<String> first = words(firstName);
        List<String> last = words(lastName);
        String full = first.isEmpty() || last.isEmpty() ? null : join(first, last);
        return new Options(full,
                compute(firstName, lastName, NameDisplay.MASKED).text(),
                compute(firstName, lastName, NameDisplay.INITIALS).text());
    }

    /**
     * Boşluğa göre kelimeler; önce görünmez karakterler (yön, sıfır genişlik, etiket; yorum metnindeki
     * TextNormalizer.stripInvisible kuralı) silinir, içinde hiç harf olmayan kelime atılır.
     */
    private static List<String> words(String name) {
        List<String> result = new ArrayList<>();
        if (name == null) {
            return result;
        }
        for (String word : TextNormalizer.stripInvisible(name).strip().split("\\s+")) {
            if (word.codePoints().anyMatch(Character::isLetter)) {
                result.add(word);
            }
        }
        return result;
    }

    private static String join(List<String> first, List<String> last) {
        List<String> all = new ArrayList<>(first);
        all.addAll(last);
        return fit(all);
    }

    /**
     * Kelimeleri boşlukla birleştirir; sonuç {@link #MAX_LENGTH} karakteri (display_name sütunu) aşarsa
     * sığan bütün kelimeler alınır ve sona "…" eklenir ("A. B. C.…"). Kelime yarıdan kesilmez; tek kelime
     * bile sığmıyorsa o kelime kesilir.
     */
    private static String fit(List<String> parts) {
        String joined = String.join(" ", parts);
        if (length(joined) <= MAX_LENGTH) {
            return joined;
        }
        StringBuilder kept = new StringBuilder();
        for (String part : parts) {
            String next = kept.isEmpty() ? part : kept + " " + part;
            if (length(next) + 1 > MAX_LENGTH) {
                break;
            }
            kept.setLength(0);
            kept.append(next);
        }
        if (kept.isEmpty()) {
            String first = parts.getFirst();
            kept.append(first, 0, first.offsetByCodePoints(0, MAX_LENGTH - 1));
        }
        return kept + "…";
    }

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private static String mask(String word) {
        long letters = word.codePoints().filter(Character::isLetter).count();
        return initial(word) + "*".repeat((int) (letters - 1));
    }

    /** Kelimedeki ilk harf, Türkçe büyük harf olarak. */
    private static String initial(String word) {
        int first = word.codePoints().filter(Character::isLetter).findFirst().orElseThrow();
        return new String(Character.toChars(first)).toUpperCase(TURKISH);
    }
}
