package com.sarikaya.e_ticaret.review.filter;

import java.util.regex.Pattern;

/**
 * Bitişik ya da bozuk yazılmış küfür (sahibin isteği 2026-12-11). Kelime listesi yalnız kelimenin tamamına ya da
 * başına bakar; burada kalıp kelimenin içinde aranır, ayrıca ikiye bölünmüş yazım ("...mua koyim") yakalanır.
 * Yakalanan yorum yalnızca incelemeye düşer, asla kendiliğinden reddedilmez.
 * <p>
 * Kalıplar bilerek dardır: "amına" tek başına aranmaz (akşamına, camına, anlamına), "siktir" aranmaz (eksiktir),
 * "siktiğim" aranmaz (sıktığım). 134.986 gerçek ürün yorumunda denendi. Yeni kalıp eklenmeden önce aynı ölçüm
 * yapılmalıdır.
 */
final class GluedProfanity {
    private static final Pattern INSIDE_WORD = Pattern.compile(
            "am(?:[iu]n?|n)[au][kgq]o[yd]|orospu|gotver|pezevenk|amcik|sikeyim|sikerim|yavsak|hasiktir|siktirgit"
                    + "|an(?:an|asin)isik");
    private static final Pattern PAIR_FIRST = Pattern.compile(".*am[iu]n?[au]");
    private static final Pattern PAIR_SECOND = Pattern.compile("[kgq]o(?:y(?:i|ayi|a|u)m|dugum).*");

    private GluedProfanity() {
    }

    /** words: {@link TextNormalizer#forWords} biçimindeki metnin sıralı kelimeleri. */
    static boolean found(String[] words) {
        String previous = "";
        for (String word : words) {
            if (INSIDE_WORD.matcher(word).find()
                    || (PAIR_SECOND.matcher(word).matches() && PAIR_FIRST.matcher(previous).matches())) {
                return true;
            }
            previous = word;
        }
        return false;
    }
}
