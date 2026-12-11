package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.exception.TooManyRequestsException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Yorum işlemleri için kullanıcı başına hız sınırı (kayan pencere, son 60 sn):
 * yorum yazma/düzenleme en çok 5, faydalı oyu en çok 30. Aşılırsa 429 RATE_LIMITED.
 * <p>
 * Yalnızca kabul edilen istekler sayılır; reddedilen istek bekleme süresini uzatmaz. Bir istek, yapıldığı
 * andan tam 60 sn sonra pencereden çıkar.
 * <p>
 * Sayaçlar bellektedir (LoginAttemptService deseni): uygulama yeniden başlayınca sıfırlanır ve tek sunucu
 * varsayılır. Servis birden fazla kopyaya çıkarsa sınır ortak bir depoya (DB/Redis) taşınmalıdır.
 */
@Service
public class ReviewRateLimiter {
    static final Duration WINDOW = Duration.ofSeconds(60);

    public enum Action {
        // SINIRSIZ YORUM (sahip kararı 2026-12-11): yazma sınırı kaldırıldı. Geri almak için: WRITE(5),
        WRITE(Integer.MAX_VALUE),
        VOTE(30);

        private final int limit;

        Action(int limit) {
            this.limit = limit;
        }
    }

    private record Key(long userId, Action action) {
    }

    private final Map<Key, Deque<Instant>> recentByKey = new ConcurrentHashMap<>();
    private final Clock clock;
    private volatile Instant lastSweep = Instant.MIN;

    @Autowired
    public ReviewRateLimiter() {
        this(Clock.systemUTC());
    }

    ReviewRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** İsteği sayar; sınır aşılmışsa saymadan TooManyRequestsException fırlatır. */
    public void check(long userId, Action action) {
        Instant now = clock.instant();
        Instant windowStart = now.minus(WINDOW);
        sweep(now, windowStart);
        boolean[] accepted = {false};
        // compute aynı anahtar için atomiktir: paralel istekler sınırı aşamaz.
        recentByKey.compute(new Key(userId, action), (key, recent) -> {
            Deque<Instant> times = recent == null ? new ArrayDeque<>() : recent;
            while (!times.isEmpty() && !times.peekFirst().isAfter(windowStart)) {
                times.pollFirst();
            }
            if (times.size() < action.limit) {
                times.addLast(now);
                accepted[0] = true;
            }
            return times;
        });
        if (!accepted[0]) {
            throw new TooManyRequestsException();
        }
    }

    /** Penceresi dolmuş anahtarları en çok 60 sn'de bir siler (bellek kullanıcı sayısıyla büyümesin). */
    private void sweep(Instant now, Instant windowStart) {
        if (lastSweep.isAfter(windowStart)) {
            return;
        }
        lastSweep = now;
        // computeIfPresent aynı anahtarın check'iyle sıraya girer: yeni sayılan istek silinmez.
        for (Key key : recentByKey.keySet()) {
            recentByKey.computeIfPresent(key, (k, times) ->
                    times.isEmpty() || !times.peekLast().isAfter(windowStart) ? null : times);
        }
    }

    int trackedKeys() {
        return recentByKey.size();
    }
}
