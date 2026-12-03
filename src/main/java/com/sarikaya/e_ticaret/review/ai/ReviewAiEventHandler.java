package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.payment.events.ProcessedMessages;
import com.sarikaya.e_ticaret.review.filter.FilterReason;
import com.sarikaya.e_ticaret.review.filter.ReviewContentFilter;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Doğrulanmış yorum yapay zekâsı olayını tek işlemde uygular.
 *  1. messageId processed_messages'a yazılır; zaten varsa olay atlanır. İşlem geri alınırsa (DLQ/tekrar) bu kayıt
 *     da geri alınır.
 *  2. Ürün yoksa → DLQ. Ürünün sayı satırı kilitlenir (kilit sırası her yerde ürün sayıları → yorum; admin
 *     gizlemesiyle sıralanır).
 *  3. sourceContentVersion ürünün bugünkü içerik sürümünden büyükse (backend'in hiç istemediği sürüm) → DLQ.
 *  4. ReviewSummaryGenerated: sürüm summary_min_version'dan küçükse (admin gizlemesinden ya da
 *     sahibinin metnini çekmesinden önceki içerik) ya da
 *     saklanan özetin sürümünden küçükse atlanır. Gerçekten gönderilen bir istekle (review_summary_requests:
 *     aynı kimlik, ürün ve sürüm; yayından önce yazılır) eşleşmeyen özet de atlanır. Süresi dolup yeniden gönderilen
 *     isteğin geç yanıtı kabul edilir: içerik sürümü aynıdır. Aksi hâlde özet içerik filtresinden (ReviewContentFilter)
 *     geçirilir; takılırsa suppressed=true saklanır (aynı sürümün görünen
 *     özeti varsa o korunur), log + review_ai.summary.suppressed sayacı. Yanıt alınan sürüm
 *     summary_answered_version'a yazılır (bu sürüm için istek yeniden gönderilmez).
 *  5. ReviewSummaryFailed: log + review_ai.summary.failed sayacı. Kalıcı hata (retryable=false) son gönderilen
 *     ya da gönderilmekte olan isteğe (summary_request_id / summary_pending_request_id) aitse o sürüm yanıtlanmış sayılır; geçici hatada istek expiresAt geçince yeniden gönderilir.
 * Özet metni hiçbir zaman loga yazılmaz; logda yalnız ürün, sürüm ve sebep kodu vardır.
 */
@Component
public class ReviewAiEventHandler {
    private static final Logger log = LoggerFactory.getLogger(ReviewAiEventHandler.class);

    private final ProcessedMessages processed;
    private final ReviewStatsService stats;
    private final ReviewContentFilter filter;
    private final JdbcTemplate jdbc;
    private final Counter suppressed;
    private final Counter failed;

    public ReviewAiEventHandler(ProcessedMessages processed, ReviewStatsService stats, ReviewContentFilter filter,
                                JdbcTemplate jdbc, MeterRegistry registry) {
        this.processed = processed;
        this.stats = stats;
        this.filter = filter;
        this.jdbc = jdbc;
        this.suppressed = Counter.builder("review_ai.summary.suppressed")
                .description("İçerik filtresine takıldığı için gösterilmeyen yapay zekâ özetleri")
                .register(registry);
        this.failed = Counter.builder("review_ai.summary.failed")
                .description("review-ai-service'in üretemediğini bildirdiği özetler")
                .register(registry);
    }

    @Transactional
    public void handle(ReviewAiEvent event) {
        if (!processed.markProcessed(event.messageId(), event.type())) {
            log.info("Yorum yapay zekâsı olayı {} daha önce işlenmiş, atlandı", event.messageId());
            return;
        }
        long productId = event.productId();
        Boolean productExists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM products WHERE id = ?)",
                Boolean.class, productId);
        if (!Boolean.TRUE.equals(productExists)) {
            throw ReviewAiEventException.deadLetter("Yorum özeti olayındaki ürün bulunamadı: " + productId);
        }
        stats.lockStats(productId);
        StatsRow row = jdbc.queryForObject("""
                SELECT content_version, summary_min_version, summary_request_id, summary_pending_request_id
                  FROM product_review_stats WHERE product_id = ?""",
                (rs, i) -> new StatsRow(rs.getLong("content_version"), rs.getLong("summary_min_version"),
                        rs.getObject("summary_request_id", UUID.class),
                        rs.getObject("summary_pending_request_id", UUID.class)),
                productId);
        if (event.sourceContentVersion() > row.contentVersion()) {
            throw ReviewAiEventException.deadLetter("Yorum özeti olayının içerik sürümü (" + event.sourceContentVersion()
                    + ") ürün " + productId + " için hiç istenmedi (güncel " + row.contentVersion() + ").");
        }
        switch (event) {
            case ReviewSummaryGenerated generated -> apply(generated, row);
            case ReviewSummaryFailed failure -> apply(failure, row);
        }
    }

    private void apply(ReviewSummaryGenerated event, StatsRow row) {
        long productId = event.productId();
        long version = event.sourceContentVersion();
        if (version < row.minVersion()) {
            log.info("Ürün {} için geri çekilen ya da gizlenen metinden önceki içeriğin (sürüm {}) özeti atlandı", productId, version);
            return;
        }
        if (!wasSent(event)) {
            log.warn("Ürün {} için gönderilmemiş bir isteğin (sürüm {}) özeti atlandı", productId, version);
            return;
        }
        List<Stored> stored = jdbc.query(
                "SELECT source_content_version, suppressed FROM product_review_summaries WHERE product_id = ?",
                (rs, i) -> new Stored(rs.getLong("source_content_version"), rs.getBoolean("suppressed")), productId);
        if (!stored.isEmpty() && version < stored.getFirst().version()) {
            log.info("Ürün {} için eski içeriğin (sürüm {}) özeti atlandı (saklanan sürüm {})",
                    productId, version, stored.getFirst().version());
            return;
        }
        Set<FilterReason> reasons = filter.check(event.summary());
        boolean hide = !reasons.isEmpty();
        if (hide) {
            suppressed.increment();
            if (!stored.isEmpty() && stored.getFirst().version() == version && !stored.getFirst().suppressed()) {
                log.warn("Ürün {} ikinci yapay zekâ özeti (sürüm {}) içerik filtresine takıldı {}; görünen özet korundu",
                        productId, version, reasons);
                markAnswered(productId, version);
                return;
            }
            log.warn("Ürün {} yapay zekâ özeti (sürüm {}) içerik filtresine takıldı {}; saklandı, gösterilmeyecek",
                    productId, version, reasons);
        }
        jdbc.update("""
                INSERT INTO product_review_summaries (product_id, summary_text, based_on_review_count, model_version,
                                                      generated_at, received_at, source_content_version, request_id,
                                                      suppressed)
                VALUES (?, ?, ?, ?, ?, now(), ?, ?, ?)
                ON CONFLICT (product_id) DO UPDATE
                   SET summary_text = EXCLUDED.summary_text,
                       based_on_review_count = EXCLUDED.based_on_review_count,
                       model_version = EXCLUDED.model_version,
                       generated_at = EXCLUDED.generated_at,
                       received_at = EXCLUDED.received_at,
                       source_content_version = EXCLUDED.source_content_version,
                       request_id = EXCLUDED.request_id,
                       suppressed = EXCLUDED.suppressed""",
                productId, event.summary(), event.basedOnReviewCount(), event.modelVersion(),
                Timestamp.from(event.generatedAt()), version, event.requestId(), hide);
        markAnswered(productId, version);
        log.info("Ürün {} yapay zekâ özeti kaydedildi (sürüm {}, model {})", productId, version, event.modelVersion());
    }

    private void apply(ReviewSummaryFailed event, StatsRow row) {
        failed.increment();
        long productId = event.productId();
        log.warn("Ürün {} için yapay zekâ özeti üretilemedi (sürüm {}): {}, tekrar denenebilir: {}",
                productId, event.sourceContentVersion(), event.errorCode(), event.retryable());
        if (!event.retryable() && (event.requestId().equals(row.requestId())
                || event.requestId().equals(row.pendingRequestId()))) {
            markAnswered(productId, event.sourceContentVersion());
        }
    }

    private boolean wasSent(ReviewSummaryGenerated event) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM review_summary_requests
                                WHERE request_id = ? AND product_id = ? AND content_version = ?)""",
                Boolean.class, event.requestId(), event.productId(), event.sourceContentVersion()));
    }

    private void markAnswered(long productId, long version) {
        jdbc.update("""
                UPDATE product_review_stats
                   SET summary_answered_version = GREATEST(summary_answered_version, ?)
                 WHERE product_id = ?""", version, productId);
    }

    private record Stored(long version, boolean suppressed) {
    }

    private record StatsRow(long contentVersion, long minVersion, UUID requestId, UUID pendingRequestId) {
    }
}
