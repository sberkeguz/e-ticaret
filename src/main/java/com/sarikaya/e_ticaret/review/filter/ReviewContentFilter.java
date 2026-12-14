package com.sarikaya.e_ticaret.review.filter;

import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Kural tabanlı yorum filtresi. Sonuç boş değilse yorum incelemeye (IN_REVIEW) düşer; PROFANITY_SEVERE varsa
 * ("kesin küfür" işaretli kelime) doğrudan reddedilir (ReviewService). Yalnızca sebep kodları saklanır. Yakalanan metin hiçbir yerde saklanmaz ve loglanmaz.
 * <ul>
 *   <li>PROFANITY / PROFANITY_SEVERE (kesin küfür işaretli kelime eşleşirse yalnız bu): yasaklı kelime listesi. WORD tam kelime, PREFIX kelime başı ({@link TextNormalizer#forWords}
 *       biçiminde: büyük/küçük harf, Türkçe harf, leet, benzer Kiril/Yunan harf, "s.a.l.a.k", "salaaak",
 *       görünmez karakter); EXACT tam kelime, Türkçe harfler korunarak ({@link TextNormalizer#forExactWords}).
 *       Listeden bağımsız olarak bitişik/bozuk yazım da PROFANITY sayılır ({@link GluedProfanity}).</li>
 *   <li>LINK: http(s)://, www., bilinen uzantılı alan adı (ornek.com, .com.tr, t.me/...), "nokta com",
 *       "dot com", "[.]". İstisna: "hızlıydı.Net" gibi cümle sonu: nokta küçük harfli bir kelimeden sonra
 *       geliyor ve uzantı Türkçede de kelime olan (net, biz, site...) ve yalnız baş harfi büyük yazılmış
 *       bir kelimeyse bağlantı sayılmaz. "ORNEK.NET", "ornek.net" ve ".com"/".tr" gibi uzantılar yine yakalanır.</li>
 *   <li>CONTACT: e-posta (ad@alan.uzantı), "[at]" / "(at)" yazımı, 10+ bitişik rakam ve telefon. Telefon için
 *       aralarında en çok 3 ayırıcı (boşluk ( ) . - / _ , *) olan rakam grupları birleştirilir; bir grubun
 *       başından başlayıp bir grubun sonunda biten birleşim (+90/0090/90/0)?5xxxxxxxxx (cep) ya da
 *       (0090/90/0)[2-4,8]xxxxxxxxx (sabit hat) ise telefon sayılır. Böylece tarih aralığı, yıl listesi ve
 *       "1000 2000 3000 TL" telefon sayılmaz; araya ya da sona sayı eklenmiş telefon yine yakalanır.</li>
 *   <li>REPEATED_CHARS: boşluk dışı aynı karakter art arda 11 ya da daha fazla.</li>
 *   <li>ALL_CAPS: en az 30 büyük/küçük harfi olan ama hiç küçük harf içermeyen metin.</li>
 * </ul>
 * Bütün desenler doğrusal sürede çalışır (her desen yalnızca bir kelimenin başından denenir); 16 KB'lık metin
 * de hızlıdır. Yine de çağıran, metnin uzunluğunu (yorum için en çok 2000 karakter) filtreden ÖNCE
 * doğrulamalıdır: doğrulanmamış, sınırsız metin filtreye verilmez.
 */
@Component
public class ReviewContentFilter {
    static final int REPEAT_LIMIT = 10;
    static final int ALL_CAPS_MIN_LETTERS = 30;

    private static final Pattern LINK = Pattern.compile(
            "https?\\s*:\\s*/\\s*/"
                    + "|(?<![a-z0-9])www\\s*\\."
                    + "|(?<![a-z0-9])(?:nokta|dot)\\s*(?:com|net|org|tr)(?![a-z0-9])"
                    + "|[\\[(]\\s*(?:\\.|nokta|dot)\\s*[\\])]");
    /** Alan adı; harf büyüklüğü korunmuş metne, büyük/küçük harf ayırt etmeden uygulanır. */
    private static final Pattern DOMAIN = Pattern.compile(
            "(?<![a-z0-9-])[a-z0-9-]+\\.(com|net|org|info|biz|xyz|shop|store|site|online|website|space|app|io|ly|me|co|tr"
                    + "|club|dev|tech|blog|link|live|tv|ai|cc|gg|ws|edu|gov|de|ru|uk|eu|az|nl)(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE);
    /** Türkçede de kelime olan uzantılar ("dev", "de" dahil): yalnız baş harfi büyükse cümle başı olabilir. */
    private static final Set<String> WORD_LIKE_TLDS = Set.of("net", "biz", "site", "shop", "online", "app", "info",
            "dev", "de", "live", "link");

    /** Alan adında ilk noktadan sonra bir karakter yeter; grup tekrarı uzun metinde yığını taşırırdı. */
    static final Pattern EMAIL = Pattern.compile(
            "(?<![a-z0-9._%+-])[a-z0-9._%+-]+@[a-z0-9-]+\\.[a-z0-9-]"
                    + "|[\\[({<]\\s*at\\s*[\\])}>]");
    private static final Pattern LONG_DIGITS = Pattern.compile("(?<!\\d)\\d{10,}");
    /** Rakam grupları ve aralarındaki ayırıcılar (boşluk ( ) . - / _ , * | : + ~ ;), grup arasında en çok 3.
     * Tekrarlar geri dönmez (possessive): rakam ve ayırıcı ayrık olduğundan sonuç aynıdır, yığın kullanılmaz. */
    static final Pattern DIGIT_RUN = Pattern.compile("(?<!\\d)\\d++(?:[\\s().\\-/_,*|:+~;]{1,3}+\\d++)++");
    private static final Pattern NON_DIGITS = Pattern.compile("\\D+");
    private static final Pattern MOBILE = Pattern.compile("(?:0090|90|0)?5\\d{9}");
    private static final Pattern LANDLINE = Pattern.compile("(?:0090|90|0)[2348]\\d{9}");
    private static final int MAX_PHONE_DIGITS = 14;

    private static final Pattern REPEATED = Pattern.compile("(\\S)\\1{" + REPEAT_LIMIT + ",}");

    private final FilterTermsCache cache;

    public ReviewContentFilter(FilterTermsCache cache) {
        this.cache = cache;
    }

    /** Uygulamanın güncel kelime listesiyle (en çok 60 sn eski) denetler. */
    public Set<FilterReason> check(String text) {
        return check(text, cache.current());
    }

    /** Saf denetim: verilen kelime listesiyle. Boş ya da null metin için boş küme. */
    public static Set<FilterReason> check(String text, FilterTerms terms) {
        Set<FilterReason> reasons = EnumSet.noneOf(FilterReason.class);
        if (text == null || text.isBlank()) {
            return reasons;
        }
        String basic = TextNormalizer.basic(text);

        FilterTerms.Hit profanity = profanity(text, terms);
        if (profanity == FilterTerms.Hit.SEVERE) {
            reasons.add(FilterReason.PROFANITY_SEVERE);
        } else if (profanity == FilterTerms.Hit.MILD) {
            reasons.add(FilterReason.PROFANITY);
        }
        if (LINK.matcher(basic).find() || hasDomain(TextNormalizer.basicKeepCase(text))) {
            reasons.add(FilterReason.LINK);
        }
        if (EMAIL.matcher(basic).find() || LONG_DIGITS.matcher(basic).find() || hasPhone(basic)) {
            reasons.add(FilterReason.CONTACT);
        }
        if (REPEATED.matcher(basic).find()) {
            reasons.add(FilterReason.REPEATED_CHARS);
        }
        if (isLongAllCaps(text)) {
            reasons.add(FilterReason.ALL_CAPS);
        }
        return reasons;
    }

    /** En ağır eşleşme; kesin küfür bulununca aramayı bırakır. */
    private static FilterTerms.Hit profanity(String text, FilterTerms terms) {
        FilterTerms.Hit hit = FilterTerms.Hit.NONE;
        String[] words = TextNormalizer.words(TextNormalizer.forWords(text));
        for (String word : words) {
            if (!word.isEmpty()) {
                hit = hit.max(terms.hitToken(word));
                if (hit == FilterTerms.Hit.SEVERE) {
                    return hit;
                }
            }
        }
        if (terms.hasExactWords()) {
            for (String word : TextNormalizer.words(TextNormalizer.forExactWords(text))) {
                if (!word.isEmpty()) {
                    hit = hit.max(terms.hitExactToken(word));
                    if (hit == FilterTerms.Hit.SEVERE) {
                        return hit;
                    }
                }
            }
        }
        if (hit == FilterTerms.Hit.NONE && GluedProfanity.found(words)) {
            return FilterTerms.Hit.MILD;
        }
        return hit;
    }

    private static boolean hasDomain(String keepCase) {
        Matcher domain = DOMAIN.matcher(keepCase);
        while (domain.find()) {
            if (!looksLikeSentenceEnd(keepCase, domain)) {
                return true;
            }
        }
        return false;
    }

    /** "hızlıydı.Net": noktadan önce küçük harf, uzantı kelime gibi ve yalnız baş harfi büyük. */
    private static boolean looksLikeSentenceEnd(String text, Matcher domain) {
        String tld = domain.group(1);
        int dot = domain.start(1) - 1;
        boolean titleCase = Character.isUpperCase(tld.charAt(0))
                && tld.substring(1).chars().allMatch(Character::isLowerCase);
        return titleCase
                && WORD_LIKE_TLDS.contains(tld.toLowerCase())
                && dot > 0 && Character.isLowerCase(text.charAt(dot - 1));
    }

    private static boolean hasPhone(String basic) {
        Matcher run = DIGIT_RUN.matcher(basic);
        while (run.find()) {
            String[] groups = NON_DIGITS.split(run.group());
            for (int start = 0; start < groups.length; start++) {
                StringBuilder digits = new StringBuilder();
                for (int end = start; end < groups.length; end++) {
                    digits.append(groups[end]);
                    if (digits.length() > MAX_PHONE_DIGITS) {
                        break;
                    }
                    if (MOBILE.matcher(digits).matches() || LANDLINE.matcher(digits).matches()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isLongAllCaps(String text) {
        String visible = text.codePoints()
                .filter(cp -> Character.getType(cp) != Character.FORMAT)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
        int cased = 0;
        for (int i = 0; i < visible.length(); ) {
            int cp = visible.codePointAt(i);
            if (Character.isLowerCase(cp)) {
                return false;
            }
            if (Character.isUpperCase(cp) || Character.isTitleCase(cp)) {
                cased++;
            }
            i += Character.charCount(cp);
        }
        return cased >= ALL_CAPS_MIN_LETTERS;
    }
}
