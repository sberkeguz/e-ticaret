package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * QA: filtre yorumun (2000) ve yapay zekâ özetinin (4000) en uzun metninde yığını taşırmamalı. Kontrol, sunucu
 * ve dinleyici iş parçacıkları gibi varsayılan yığınlı ayrı bir iş parçacığında yapılır.
 */
class ReviewFilterStackQaTest {

    @ParameterizedTest(name = "{0} x {1}")
    @CsvSource({"a,2000", "a,4000", "'a ',2000", "'a ',4000", "a.,2000", "a.,4000", "'0 ',2000", "'0 ',4000", "www,2000",
            "www,4000", "a@,2000", "a@,4000", "a@a.a.,2000", "a@a.a.,4000", "İ,2000", "İ,4000", "ä,2000",
            "ä,4000", "1-,2000", "1-,4000"})
    void longestAllowedTextDoesNotOverflowTheStack(String unit, int length) throws InterruptedException {
        String text = unit.repeat(length / unit.length() + 1).substring(0, length);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                ReviewContentFilter.check(text, FilterTerms.of(List.of()));
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        thread.start();
        thread.join();
        assertNull(thrown.get(), () -> String.valueOf(thrown.get()));
    }
}
