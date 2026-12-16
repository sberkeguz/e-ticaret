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
 * Analiz ve konu keşfi turlarını zamanlar. Yalnız review-ai.analysis.enabled=true iken kurulur (varsayılan kapalı:
 * servis analiz modelleriyle kurulmadan istek kuyruğa birikmesin). Kapalıyken yorumlar sayılmaya devam eder;
 * açılınca bekleyen yorumlar ilk turlarda gönderilir. Turlar kendi iş parçacığında koşar (özet zamanlayıcısıyla aynı
 * gerekçe: uygulamanın tek zamanlayıcı iş parçacığını ödeme işleri paylaşır). Servis hazır değilse
 * ({@link ReviewAiPower#requestsAllowed}) tur atlanır; özet düğmesi bu turları etkilemez.
 */
@Component
@ConditionalOnProperty(name = "review-ai.analysis.enabled", havingValue = "true")
public class ReviewAnalysisScheduler {
    private static final Logger log = LoggerFactory.getLogger(ReviewAnalysisScheduler.class);

    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("review-analysis").daemon(true).factory());
    private final AtomicBoolean running = new AtomicBoolean();
    private final ReviewAnalysisRequester requester;
    private final ProductTypeRequester productTypes;
    private final QuestionCheckRequester questions;
    private final ReviewAiPower power;

    public ReviewAnalysisScheduler(ReviewAnalysisRequester requester, ProductTypeRequester productTypes,
                                   QuestionCheckRequester questions, ReviewAiPower power) {
        this.requester = requester;
        this.productTypes = productTypes;
        this.questions = questions;
        this.power = power;
    }

    /** Analiz istekleri, ardından türü sorulmamış ürünler ve bekleyen sorular (aynı tur; servis hazır değilse hiçbiri gitmez). */
    @Scheduled(fixedDelayString = "${review-ai.analysis.interval-ms:30000}",
            initialDelayString = "${review-ai.analysis.initial-delay-ms:60000}")
    public void round() {
        submit(() -> {
            requester.requestDue();
            productTypes.requestDue();
            questions.requestDue();
        });
    }

    @Scheduled(cron = "${review-ai.analysis.discovery-cron:0 30 4 * * *}")
    public void discovery() {
        submit(requester::requestDiscovery);
    }

    private void submit(Runnable task) {
        if (!power.requestsAllowed() || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            worker.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.error("Yorum analizi turu başarısız; sonraki turda yeniden denenir", e);
                } finally {
                    running.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            running.set(false);
        }
    }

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
