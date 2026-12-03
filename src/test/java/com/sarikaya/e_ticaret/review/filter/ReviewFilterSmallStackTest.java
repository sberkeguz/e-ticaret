package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Filtre, izin verilen en uzun metinde (4000) varsayılanın (1 MB) dörtte biri yığınla da taşmaz ve hızlıdır. Küçük
 * yığın, sonucu JVM'in ısınmasından bağımsız kılar. Bazı karakterler NFKC ile 18 kata kadar uzar.
 */
class ReviewFilterSmallStackTest {
    private static final long STACK = 256 * 1024;
    private static final FilterTerms TERMS = FilterTerms.of(List.of(
            new FilterTerms.Term("salak", MatchType.WORD), new FilterTerms.Term("piç", MatchType.EXACT)));

    @ParameterizedTest
    @ValueSource(strings = {"1-", "a.", "a ", "0 ", "1", "a", "aa ", "ab.", "a@", "a@a.a.", "@a.", "a@a", "www", "www ",
            "http ", "https:", "/ ", "( ", "[.", "nokta ", "dot", "İ", "ä", "a\u0301", "\u0301", "\uFDFA", "⒈", "⑴", "½",
            "😀", "😀 ", "𝐚.", "1 (", "1()-", "a-b.", "com.", "-", ".", "\n", "1\n", "\u00AD", "ﬃ ", "1-a."})
    void longestTextNeitherOverflowsNorSlows(String unit) {
        assertFilters(unit.repeat(4000 / unit.length()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a@a", "http:", "www", "nokta", "(", "1", "a", "x y z ", "5 3 2 "})
    void longTailAroundATrigger(String trigger) {
        for (String tail : List.of(" ", ".a", "1-", "1", "a.", "- ", "a ", "/")) {
            assertFilters((trigger + tail.repeat(4000)).substring(0, 4000));
            assertFilters(tail.repeat(4000).substring(0, 3900) + trigger);
        }
    }

    private static void assertFilters(String text) {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                ReviewContentFilter.check(text, TERMS);
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "filtre", STACK);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            thread.start();
            thread.join();
        });
        assertNull(thrown.get(), () -> text.substring(0, 12) + "… → " + thrown.get());
    }
}
