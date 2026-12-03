package com.sarikaya.e_ticaret.review.filter;

/**
 * Yasaklı kelimenin eşleşme biçimi.
 * <ul>
 *   <li>WORD: tam kelime, Türkçe harfler düzleştirilerek ("şerefsiz" "serefsiz" yazımını da yakalar).</li>
 *   <li>PREFIX: kelime başı, düzleştirilerek ("salak" → "salaklar").</li>
 *   <li>EXACT: tam kelime, Türkçe harfler (ç, ş, ğ, ö, ü) korunarak. Düzleştirilmiş hali başka dilde masum bir
 *       kelime olan terimler için ("piç" yakalanır, İngilizce "pic" yakalanmaz).</li>
 * </ul>
 */
public enum MatchType {
    WORD,
    PREFIX,
    EXACT
}
