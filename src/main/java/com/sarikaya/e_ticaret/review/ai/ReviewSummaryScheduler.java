package com.sarikaya.e_ticaret.review.ai;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Özet isteği turunu zamanlar ({@link ReviewSummaryRequester#requestDue}). Yalnız review-ai.enabled=true iken kurulur
 * (varsayılan kapalı): kapalıyken istek gönderilmez ve istek işareti yazılmaz; içerik sürümü ilerlemeye devam eder,
 * açılınca bekleyen ürünler ilk turlarda gönderilir. Saklanan özetin gösterilmesi ve gelen olaylar bundan etkilenmez.
 * <p>
 * Tur kendi iş parçacığında koşar: uygulamanın zamanlayıcısı tek iş parçacıklıdır ve ödeme işleri (outbox, broker
 * denetimi) onu paylaşır; yavaş ya da takılı bir tur onları bekletmez. Tur sürerken gelen zamanlama atlanır;
 * özet düğmesi kapalıysa ya da servis hazır değilse ({@link ReviewAiPower#summaryAllowed}) tur hiç başlamaz.
 */
@Component
@ConditionalOnProperty(name = "review-ai.enabled", havingValue = "true")
public class ReviewSummaryScheduler {
    private static final Logger log = LoggerFactory.getLogger(ReviewSummaryScheduler.class);

    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("review-summary").daemon(true).factory());
    private final AtomicBoolean running = new AtomicBoolean();
    private final ReviewSummaryRequester requester;
    private final ReviewAiPower power;

    public ReviewSummaryScheduler(ReviewSummaryRequester requester, ReviewAiPower power) {
        this.requester = requester;
        this.power = power;
    }

    @Scheduled(fixedDelayString = "${review-ai.request-interval-ms:60000}",
            initialDelayString = "${review-ai.request-initial-delay-ms:60000}")
    public void round() {
        if (!power.summaryAllowed() || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            worker.execute(this::runRound);
        } catch (RejectedExecutionException e) {
            running.set(false); // uygulama kapanıyor
        }
    }

    private void runRound() {
        try {
            requester.requestDue();
        } catch (RuntimeException e) {
            log.error("Özet isteği turu başarısız; sonraki turda yeniden denenir", e);
        } finally {
            running.set(false);
        }
    }

    /** Süren tur kesilmez; en çok 10 sn beklenir. */
    @PreDestroy
    void stop() {
        worker.shutdown();
        try {
            worker.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
