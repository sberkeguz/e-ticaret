package com.sarikaya.e_ticaret.review.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** review-ai.enabled: yalnız "true" iken zamanlanmış istek turu vardır; kapalıyken requestDue hiç çağrılmaz. */
class ReviewSummarySchedulerTest {
    private final ReviewSummaryRequester requester = mock(ReviewSummaryRequester.class);
    // Mockito verify(timeout) synchronized metodun kilidini tutup turu durdururdu; bu yüzden sayaç.
    private final AtomicInteger rounds = new AtomicInteger();
    private final ReviewAiPower power = org.mockito.Mockito.mock(ReviewAiPower.class);
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(Scheduling.class, ReviewSummaryScheduler.class)
            .withBean(ReviewSummaryRequester.class, () -> requester)
            .withBean(ReviewAiPower.class, () -> power)
            .withPropertyValues("review-ai.request-interval-ms=20", "review-ai.request-initial-delay-ms=1");

    @BeforeEach
    void countRounds() {
        when(power.summaryAllowed()).thenReturn(true);
        when(requester.requestDue()).thenAnswer(call -> rounds.incrementAndGet());
    }

    @EnableScheduling
    static class Scheduling {
    }

    @Test
    void offByDefault() {
        context.run(c -> {
            Thread.sleep(200);
            assertEquals(0, rounds.get());
            assertEquals(0, c.getBeansOfType(ReviewSummaryScheduler.class).size());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "", "yes", "1"})
    void offUnlessTrue(String value) {
        context.withPropertyValues("review-ai.enabled=" + value)
                .run(c -> {
                    Thread.sleep(150);
                    assertEquals(0, rounds.get());
                });
    }

    /** Özet düğmesi kapalıysa (ya da servis hazır değilse) istek gitmez; açınca turlar kendiliğinden başlar. */
    @Test
    void noRoundWhilePowerIsOff() {
        when(power.summaryAllowed()).thenReturn(false);
        context.withPropertyValues("review-ai.enabled=true").run(c -> {
            Thread.sleep(200);
            assertEquals(0, rounds.get());
            when(power.summaryAllowed()).thenReturn(true);
            for (int i = 0; i < 100 && rounds.get() < 1; i++) {
                Thread.sleep(20);
            }
            assertTrue(rounds.get() >= 1);
        });
    }

    @Test
    void onRunsRounds() {
        context.withPropertyValues("review-ai.enabled=true")
                .run(c -> {
                    for (int i = 0; i < 100 && rounds.get() < 2; i++) {
                        Thread.sleep(20);
                    }
                    assertTrue(rounds.get() >= 2, "tur sayısı: " + rounds.get());
                });
    }

    /** Takılı tur çağıran (zamanlayıcı) iş parçacığını bekletmez; ikinci tur onun üstüne başlamaz. */
    @Test
    void stuckRoundDoesNotBlockTheSharedSchedulerThread() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch otherJob = new java.util.concurrent.CountDownLatch(5);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        when(requester.requestDue()).thenAnswer(call -> {
            rounds.incrementAndGet();
            entered.countDown();
            release.await();
            return 0;
        });
        rounds.set(0); // yeniden stub'lama eski yanıtı bir kez çağırdı
        context.withPropertyValues("review-ai.enabled=true").withBean(PaymentLikeJob.class, () -> new PaymentLikeJob(otherJob))
                .run(c -> {
                    try {
                        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        assertTrue(otherJob.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        assertEquals(1, rounds.get());
                    } finally {
                        release.countDown();
                    }
                });
    }

    @Test
    void failedRoundIsRetriedOnTheNextTick() {
        when(requester.requestDue()).thenAnswer(call -> {
            rounds.incrementAndGet();
            throw new IllegalStateException("deneme");
        });
        rounds.set(0);
        context.withPropertyValues("review-ai.enabled=true").run(c -> {
            for (int i = 0; i < 100 && rounds.get() < 2; i++) {
                Thread.sleep(20);
            }
            assertTrue(rounds.get() >= 2);
        });
    }

    /** Sayacı yalnız takılı tur başladıktan sonra azalır. */
    class PaymentLikeJob {
        private final java.util.concurrent.CountDownLatch latch;

        PaymentLikeJob(java.util.concurrent.CountDownLatch latch) {
            this.latch = latch;
        }

        @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 20)
        public void run() {
            if (rounds.get() > 0) {
                latch.countDown();
            }
        }
    }
}
