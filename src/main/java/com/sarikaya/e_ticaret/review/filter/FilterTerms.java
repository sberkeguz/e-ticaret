package com.sarikaya.e_ticaret.review.filter;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Yasaklı kelime listesinin eşleştirmeye hazır, değişmez hali. Kelimeler
 * {@link TextNormalizer#normalizeTerm(String, MatchType)} ile normalleştirilir; tek kelime olamayan (null
 * dönen) kayıtlar atlanır. "Kesin küfür" (severe) işaretli kelime yorumu yöneticiye sormadan reddettirir
 * (sahip kararı 2026-12-09); diğerleri incelemeye düşürür.
 */
public final class FilterTerms {
    public record Term(String term, MatchType matchType, boolean severe) {
        public Term(String term, MatchType matchType) {
            this(term, matchType, false);
        }
    }

    /** Bir kelimenin eşleşme sonucu; SEVERE &gt; MILD &gt; NONE. */
    public enum Hit {
        NONE, MILD, SEVERE;

        Hit max(Hit other) {
            return other.ordinal() > ordinal() ? other : this;
        }
    }

    private record Prefix(String prefix, boolean severe) {
    }

    private final Map<String, Boolean> words;
    private final List<Prefix> prefixes;
    private final Map<String, Boolean> exactWords;

    private FilterTerms(Map<String, Boolean> words, List<Prefix> prefixes, Map<String, Boolean> exactWords) {
        this.words = words;
        this.prefixes = prefixes;
        this.exactWords = exactWords;
    }

    public static FilterTerms of(Collection<Term> terms) {
        Map<String, Boolean> words = new HashMap<>();
        Map<String, Boolean> prefixes = new HashMap<>();
        Map<String, Boolean> exactWords = new HashMap<>();
        for (Term term : terms) {
            String normalized = TextNormalizer.normalizeTerm(term.term(), term.matchType());
            if (normalized == null) {
                continue;
            }
            Map<String, Boolean> target = switch (term.matchType()) {
                case WORD -> words;
                case PREFIX -> prefixes;
                case EXACT -> exactWords;
            };
            target.merge(normalized, term.severe(), Boolean::logicalOr);
        }
        return new FilterTerms(Map.copyOf(words),
                prefixes.entrySet().stream().map(e -> new Prefix(e.getKey(), e.getValue())).toList(),
                Map.copyOf(exactWords));
    }

    public int size() {
        return words.size() + prefixes.size() + exactWords.size();
    }

    /** WORD ve PREFIX terimleri; token {@link TextNormalizer#forWords} biçiminde tek bir kelime olmalıdır. */
    public boolean matchesToken(String token) {
        return hitToken(token) != Hit.NONE;
    }

    /** {@link #matchesToken} gibi; eşleşen en ağır kelimenin seviyesini döner. */
    public Hit hitToken(String token) {
        Hit hit = level(words.get(token));
        if (hit == Hit.SEVERE) {
            return hit;
        }
        for (Prefix prefix : prefixes) {
            if (token.startsWith(prefix.prefix())) {
                hit = hit.max(level(prefix.severe()));
                if (hit == Hit.SEVERE) {
                    return hit;
                }
            }
        }
        return hit;
    }

    /** EXACT terimleri; token {@link TextNormalizer#forExactWords} biçiminde tek bir kelime olmalıdır. */
    public boolean matchesExactToken(String token) {
        return exactWords.containsKey(token);
    }

    /** {@link #matchesExactToken} gibi; seviyeyi döner. */
    public Hit hitExactToken(String token) {
        return level(exactWords.get(token));
    }

    boolean hasExactWords() {
        return !exactWords.isEmpty();
    }

    private static Hit level(Boolean severe) {
        if (severe == null) {
            return Hit.NONE;
        }
        return severe ? Hit.SEVERE : Hit.MILD;
    }
}
