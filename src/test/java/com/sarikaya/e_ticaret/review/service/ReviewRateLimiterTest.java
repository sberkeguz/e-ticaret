package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.exception.TooManyRequestsException;
import com.sarikaya.e_ticaret.review.service.ReviewRateLimiter.Action;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Kayan pencere: 60 sn içinde en çok 30 oy; kullanıcı başına ayrı. SINIRSIZ YORUM (2026-12-11): yazma sınırı
 * kaldırıldığı için pencere davranışı oy üzerinden denetlenir.
 */
class ReviewRateLimiterTest {
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
    private final ReviewRateLimiter limiter = new ReviewRateLimiter(clock);

    @Test
    void expiredKeysAreDroppedButActiveOnesKeepCounting() {
        for (long user = 1; user <= 100; user++) {
            limiter.check(user, Action.VOTE);
        }
        clock.advance(Duration.ofSeconds(30));
        for (int i = 0; i < 30; i++) {
            limiter.check(200L, Action.VOTE);
        }
        clock.advance(Duration.ofSeconds(31));
        assertThrows(TooManyRequestsException.class, () -> limiter.check(200L, Action.VOTE));
        assertEquals(1, limiter.trackedKeys());
    }

    @Test
    void overTheLimitIsRejectedWith429() {
        for (int i = 0; i < 30; i++) {
            limiter.check(1L, Action.VOTE);
        }

        TooManyRequestsException e = assertThrows(TooManyRequestsException.class, () -> limiter.check(1L, Action.VOTE));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, e.getStatus());
        assertEquals("RATE_LIMITED", e.getCode());
        assertEquals("Çok fazla işlem yaptınız, lütfen biraz bekleyin.", e.getMessage());
    }

    @Test
    void windowOpensAgainSixtySecondsAfterTheOldestRequest() {
        for (int i = 0; i < 30; i++) {
            limiter.check(1L, Action.VOTE);
        }
        clock.advance(Duration.ofSeconds(60).minusMillis(1));
        assertThrows(TooManyRequestsException.class, () -> limiter.check(1L, Action.VOTE));

        clock.advance(Duration.ofMillis(1));
        assertDoesNotThrow(() -> limiter.check(1L, Action.VOTE));
    }

    @Test
    void windowSlidesOneRequestAtATime() {
        for (int i = 0; i < 25; i++) {
            limiter.check(1L, Action.VOTE);
        }
        for (int i = 0; i < 5; i++) {
            clock.advance(Duration.ofSeconds(10));
            limiter.check(1L, Action.VOTE);
        }
        // Şimdi t=50 sn. t=65'te yalnızca t=0'daki 25 istek pencereden çıkmıştır.
        clock.advance(Duration.ofSeconds(15));
        for (int i = 0; i < 25; i++) {
            limiter.check(1L, Action.VOTE);
        }
        assertThrows(TooManyRequestsException.class, () -> limiter.check(1L, Action.VOTE));
    }

    @Test
    void rejectedRequestsDoNotExtendTheWait() {
        for (int i = 0; i < 30; i++) {
            limiter.check(1L, Action.VOTE);
        }
        for (int i = 0; i < 10; i++) {
            clock.advance(Duration.ofSeconds(5));
            assertThrows(TooManyRequestsException.class, () -> limiter.check(1L, Action.VOTE));
        }
        clock.advance(Duration.ofSeconds(10));
        assertDoesNotThrow(() -> limiter.check(1L, Action.VOTE));
    }

    @Test
    void thirtyVotesPassAndTheThirtyFirstIsRejected() {
        for (int i = 0; i < 30; i++) {
            limiter.check(1L, Action.VOTE);
        }
        assertThrows(TooManyRequestsException.class, () -> limiter.check(1L, Action.VOTE));
    }

    @Test
    void writingIsNotLimited() {
        for (int i = 0; i < 500; i++) {
            limiter.check(1L, Action.WRITE);
        }
        assertDoesNotThrow(() -> limiter.check(1L, Action.WRITE));
    }

    @Test
    void usersAndActionsHaveSeparateLimits() {
        for (int i = 0; i < 30; i++) {
            limiter.check(1L, Action.VOTE);
        }
        assertThrows(TooManyRequestsException.class, () -> limiter.check(1L, Action.VOTE));

        assertDoesNotThrow(() -> limiter.check(2L, Action.VOTE));
        assertDoesNotThrow(() -> limiter.check(1L, Action.WRITE));
    }

    @Test
    void parallelRequestsCannotSlipPastTheLimit() throws Exception {
        int threads = 60;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger passed = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    try {
                        limiter.check(1L, Action.VOTE);
                        passed.incrementAndGet();
                    } catch (TooManyRequestsException ignored) {
                        // beklenen
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }
        assertEquals(30, passed.get());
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
