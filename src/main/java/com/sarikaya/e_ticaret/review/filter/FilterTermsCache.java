package com.sarikaya.e_ticaret.review.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Yasaklı kelime listesinin önbelleği. Liste veritabanından (yalnızca active = true) okunur ve 60 sn
 * tutulur; admin listeyi değiştirince en geç 60 sn içinde (ya da {@link #invalidate} ile hemen) geçerli olur.
 * <p>
 * Yenileme başarısız olursa son okunan liste kullanılmaya devam edilir ve sonraki çağrıda yeniden denenir.
 * Liste hiç okunamadıysa hata çağırana gider: yorum filtresiz yayımlanmaz.
 */
@Component
public class FilterTermsCache {
    static final Duration TTL = Duration.ofSeconds(60);
    private static final Logger log = LoggerFactory.getLogger(FilterTermsCache.class);

    private record Snapshot(FilterTerms terms, Instant expiresAt) {
    }

    private final ReviewFilterTermRepository repository;
    private final Clock clock;
    private volatile Snapshot snapshot;

    @Autowired
    public FilterTermsCache(ReviewFilterTermRepository repository) {
        this(repository, Clock.systemUTC());
    }

    FilterTermsCache(ReviewFilterTermRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    public FilterTerms current() {
        Snapshot current = snapshot;
        if (current != null && clock.instant().isBefore(current.expiresAt())) {
            return current.terms();
        }
        synchronized (this) {
            current = snapshot;
            Instant now = clock.instant();
            if (current != null && now.isBefore(current.expiresAt())) {
                return current.terms();
            }
            try {
                FilterTerms loaded = FilterTerms.of(repository.findAllByActiveTrue().stream()
                        .map(t -> new FilterTerms.Term(t.getTerm(), t.getMatchType(), t.isSevere()))
                        .toList());
                snapshot = new Snapshot(loaded, now.plus(TTL));
                return loaded;
            } catch (RuntimeException e) {
                if (current == null) {
                    throw e;
                }
                // Kelimelerin kendisi loglanmaz; yalnızca hata türü.
                log.warn("Yorum filtresi kelime listesi yenilenemedi, son liste kullanılıyor: {}", e.getClass().getSimpleName());
                return current.terms();
            }
        }
    }

    /** Sonraki çağrıda liste yeniden okunur; o ana kadar (ve okuma başarısız olursa) eski liste geçerlidir. */
    public void invalidate() {
        Snapshot current = snapshot;
        if (current != null) {
            snapshot = new Snapshot(current.terms(), Instant.MIN);
        }
    }

    /**
     * Admin değişikliği için: transaction içindeyse commit'ten sonra, değilse hemen temizler. Commit'ten önce
     * temizlemek, başka bir isteğin eski listeyi yeniden okuyup 60 sn tutmasına yol açabilirdi.
     */
    public void invalidateAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidate();
                }
            });
        } else {
            invalidate();
        }
    }
}
