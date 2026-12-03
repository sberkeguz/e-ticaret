package com.sarikaya.e_ticaret.review.filter;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Yasaklı kelime listesinin eşleştirmeye hazır, değişmez hali. Kelimeler
 * {@link TextNormalizer#normalizeTerm(String, MatchType)} ile normalleştirilir; tek kelime olamayan (null
 * dönen) kayıtlar atlanır.
 */
public final class FilterTerms {
    public record Term(String term, MatchType matchType) {
    }

    private final Set<String> words;
    private final List<String> prefixes;
    private final Set<String> exactWords;

    private FilterTerms(Set<String> words, List<String> prefixes, Set<String> exactWords) {
        this.words = words;
        this.prefixes = prefixes;
        this.exactWords = exactWords;
    }

    public static FilterTerms of(Collection<Term> terms) {
        Set<String> words = new HashSet<>();
        Set<String> prefixes = new HashSet<>();
        Set<String> exactWords = new HashSet<>();
        for (Term term : terms) {
            String normalized = TextNormalizer.normalizeTerm(term.term(), term.matchType());
            if (normalized == null) {
                continue;
            }
            switch (term.matchType()) {
                case WORD -> words.add(normalized);
                case PREFIX -> prefixes.add(normalized);
                case EXACT -> exactWords.add(normalized);
            }
        }
        return new FilterTerms(Set.copyOf(words), List.copyOf(prefixes), Set.copyOf(exactWords));
    }

    public int size() {
        return words.size() + prefixes.size() + exactWords.size();
    }

    /** WORD ve PREFIX terimleri; token {@link TextNormalizer#forWords} biçiminde tek bir kelime olmalıdır. */
    public boolean matchesToken(String token) {
        if (words.contains(token)) {
            return true;
        }
        for (String prefix : prefixes) {
            if (token.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** EXACT terimleri; token {@link TextNormalizer#forExactWords} biçiminde tek bir kelime olmalıdır. */
    public boolean matchesExactToken(String token) {
        return exactWords.contains(token);
    }

    boolean hasExactWords() {
        return !exactWords.isEmpty();
    }
}
