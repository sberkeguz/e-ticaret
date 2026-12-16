package com.sarikaya.e_ticaret.question;

import com.sarikaya.e_ticaret.exception.TooManyRequestsException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Soru sorma hız sınırı: üye başına ya da (misafirde) IP başına son bir saatte en çok {@link #LIMIT} soru.
 * Aşılırsa 429. Yalnızca kabul edilen istekler sayılır.
 * <p>
 * Sayaçlar bellektedir (ReviewRateLimiter deseni): IP veritabanına yazılmaz, uygulama yeniden başlayınca
 * sıfırlanır ve tek sunucu varsayılır. Servis birden fazla kopyaya çıkarsa ortak bir depoya taşınmalıdır.
 */
@Component
public class ProductQuestionRateLimiter {
    static final int LIMIT = 5;
    static final Duration WINDOW = Duration.ofHours(1);

    private final Map<String, Deque<Instant>> recentByKey = new ConcurrentHashMap<>();
    private final Clock clock;
    private volatile Instant lastSweep = Instant.MIN;

    @Autowired
    public ProductQuestionRateLimiter() {
        this(Clock.systemUTC());
    }

    ProductQuestionRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** userId varsa üye, yoksa IP anahtarıyla sayar. */
    public void check(Long userId, String ip) {
        String key = userId != null ? "u:" + userId : "ip:" + (ip == null || ip.isBlank() ? "unknown" : ip.trim());
        Instant now = clock.instant();
        Instant windowStart = now.minus(WINDOW);
        sweep(now, windowStart);
        boolean[] accepted = {false};
        recentByKey.compute(key, (k, recent) -> {
            Deque<Instant> times = recent == null ? new ArrayDeque<>() : recent;
            while (!times.isEmpty() && !times.peekFirst().isAfter(windowStart)) {
                times.pollFirst();
            }
            if (times.size() < LIMIT) {
                times.addLast(now);
                accepted[0] = true;
            }
            return times;
        });
        if (!accepted[0]) {
            throw new TooManyRequestsException("Çok fazla soru gönderdiniz. Lütfen bir saat sonra tekrar deneyin.");
        }
    }

    /** Penceresi dolmuş anahtarları en çok dakikada bir siler. */
    private void sweep(Instant now, Instant windowStart) {
        if (lastSweep.isAfter(now.minus(Duration.ofMinutes(1)))) {
            return;
        }
        lastSweep = now;
        for (String key : recentByKey.keySet()) {
            recentByKey.computeIfPresent(key, (k, times) ->
                    times.isEmpty() || !times.peekLast().isAfter(windowStart) ? null : times);
        }
    }

    /** Testler için: bütün sayaçları sıfırlar. */
    void clear() {
        recentByKey.clear();
    }
}
