package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Kelime listesi veritabanından okunur ve 60 sn önbellekte tutulur; admin değişikliği için temizlenebilir. */
class FilterTermsCacheTest {
    private final ReviewFilterTermRepository repository = mock(ReviewFilterTermRepository.class);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
    private final FilterTermsCache cache = new FilterTermsCache(repository, clock);

    @Test
    void termsAreLoadedOnceAndKeptForSixtySeconds() {
        when(repository.findAllByActiveTrue()).thenReturn(List.of(term("salak", MatchType.PREFIX)));

        assertTrue(cache.current().matchesToken("salaklar"));
        clock.advance(Duration.ofSeconds(59));
        assertTrue(cache.current().matchesToken("salak"));

        verify(repository, times(1)).findAllByActiveTrue();
    }

    @Test
    void newTermsAreSeenAfterSixtySeconds() {
        when(repository.findAllByActiveTrue())
                .thenReturn(List.of(term("salak", MatchType.PREFIX)))
                .thenReturn(List.of(term("ahmak", MatchType.WORD)));

        assertFalse(cache.current().matchesToken("ahmak"));
        clock.advance(Duration.ofSeconds(60));

        assertTrue(cache.current().matchesToken("ahmak"));
        assertFalse(cache.current().matchesToken("salak"));
    }

    @Test
    void invalidateForcesReloadOnNextUse() {
        when(repository.findAllByActiveTrue())
                .thenReturn(List.of(term("salak", MatchType.PREFIX)))
                .thenReturn(List.of(term("ahmak", MatchType.WORD)));
        cache.current();

        cache.invalidate();

        assertTrue(cache.current().matchesToken("ahmak"));
    }

    @Test
    void failedReloadKeepsTheLastKnownList() {
        when(repository.findAllByActiveTrue())
                .thenReturn(List.of(term("salak", MatchType.PREFIX)))
                .thenThrow(new DataAccessResourceFailureException("veritabanı yok"));
        cache.current();
        clock.advance(Duration.ofSeconds(61));

        assertTrue(cache.current().matchesToken("salak"));
    }

    @Test
    void firstLoadFailureIsNotHidden() {
        // Liste hiç okunamadıysa yorum filtresiz yayımlanmasın: hata çağırana gider.
        when(repository.findAllByActiveTrue()).thenThrow(new DataAccessResourceFailureException("veritabanı yok"));

        assertThrows(DataAccessResourceFailureException.class, cache::current);
    }

    @Test
    void termsThatCannotBeSingleWordsAreSkipped() {
        when(repository.findAllByActiveTrue()).thenReturn(List.of(
                term("iki kelime", MatchType.WORD), term("  ", MatchType.WORD), term("12", MatchType.WORD),
                term("Ahmak", MatchType.WORD)));

        FilterTerms terms = cache.current();

        assertTrue(terms.matchesToken("ahmak"));
        assertFalse(terms.matchesToken("iki"));
        assertFalse(terms.matchesToken("ikikelime"));
    }

    private static ReviewFilterTerm term(String term, MatchType type) {
        return new ReviewFilterTerm(term, TextNormalizer.normalizeTerm(term), type);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
