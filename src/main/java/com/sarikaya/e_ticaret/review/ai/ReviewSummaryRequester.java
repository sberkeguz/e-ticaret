package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.messaging.ConfirmedPublisher;
import com.sarikaya.e_ticaret.review.service.ReviewEligibility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Yapay zekâ özeti isteği gönderici (ödeme outbox'ı değil; "istek bekliyor" durumu ürünün sayı satırındadır).
 *
 * Bir ürün için istek şu durumda gider (ürün aktif, yayındaki metinli yorum en az 5):
 * <ul>
 *   <li>İçerik sürümü son istenenden büyük ve son değişiklikten bu yana bekleme süresi (varsayılan 5 dk) geçti
 *       ya da admin gizlemesi / sahibinin metnini çekmesi isteği acil işaretledi (summary_urgent);
 *       ya da istenmemiş ilk değişikliğin üzerinden 1 saat ({@link #MAX_WAIT}) geçti ve son istekten (ya da yayın
 *       denemesinden) bu yana bekleme süresi doldu: aralıksız düzenleme isteği süresiz erteleyemez;</li>
 *   <li>ya da güncel sürüm istendi ama yanıtı (özet ya da kalıcı hata) gelmedi ve isteğin expiresAt'i geçti.
 *       review_ai kendi kuyruğunu boşaltabilir, servis çökebilir ya da süresi geçen isteğe yanıt vermez; istek
 *       işareti kalıcı sonuç sayılmaz.</li>
 * </ul>
 * Sıra: (tx1, REPEATABLE READ, salt okunur) anlık görüntü → istek kaydını yaz (summary_pending_request_id ve
 * review_summary_requests; yanıt işaretten önce gelebilir), bu arada içerik değiştiyse gönderme → (işlem dışında)
 * yayın + yayıncı onayı → (tx2) işaret. Acil işareti yayından önce silinir, yayın başarısızsa geri konur; yayın
 * sırasında konan işaret böylece ayırt edilir. Arada çökme olursa istek normal bekleme süresiyle gider.
 * Yayın başarısızsa (broker kapalı, "reviews" exchange'i yok, istek kuyruğu dolu: reject-publish) "istendi" işareti
 * değişmez, tur durur ve sonraki turda yeniden denenir; hata dışarı taşmaz, açılışı ve ödemeyi etkilemez. tx2'den önce çökme isteği bir kez daha gönderir;
 * zararsızdır, yanıt içerik sürümüyle eşleşir.
 *
 * Gövde yalnızca yayındaki metinli yorumları "önerilen" sırada (helpfulCount azalan, eşitlikte en yeni) ilk 20
 * olarak taşır; HIDDEN/IN_REVIEW/REJECTED/DELETED yorum ve metinsiz yorum gövdeye girmez (metinsizler yalnız
 * sayılarda). Yazarın adı, kullanıcı id'si, e-postası gövdede yoktur. Yorum metni loga yazılmaz.
 */
@Component
public class ReviewSummaryRequester {
    private static final Logger log = LoggerFactory.getLogger(ReviewSummaryRequester.class);
    static final int MAX_REVIEWS = 20;
    static final int BATCH = 20;
    /** Sürekli değişen içerikte bekleme süresinin erteleyebileceği en uzun süre (ilk istenmemiş değişiklikten). */
    static final Duration MAX_WAIT = Duration.ofHours(1);
    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private static final String DUE_SQL = """
            SELECT s.product_id
              FROM product_review_stats s
              JOIN products p ON p.id = s.product_id
             WHERE p.active
               AND s.text_count >= :minText
               AND s.content_version >= 1
               AND ((s.content_version > s.summary_requested_version
                     AND (s.summary_urgent
                          OR coalesce(s.content_changed_at, '-infinity') <= now() - make_interval(secs => :debounce)
                          OR (s.content_pending_since <= now() - make_interval(secs => :maxWait)
                              AND coalesce(s.summary_requested_at, '-infinity') <= now() - make_interval(secs => :debounce)
                              AND coalesce(s.summary_pending_at, '-infinity') <= now() - make_interval(secs => :debounce))))
                 OR (s.content_version = s.summary_requested_version
                     AND s.summary_answered_version < s.content_version
                     AND coalesce(s.summary_request_expires_at, '-infinity') <= now()))
             ORDER BY s.summary_urgent DESC, s.content_changed_at, s.product_id
             LIMIT :batch""";

    private static final String REVIEWS_SQL = """
            SELECT r.id, r.rating, r.body, r.created_at, r.edited_at IS NOT NULL AS edited, r.helpful_count,
                   %s AS verified_purchase
              FROM product_reviews r
             WHERE r.product_id = :productId
               AND r.status = 'PUBLISHED'
               AND r.body IS NOT NULL
             ORDER BY r.helpful_count DESC, r.created_at DESC, r.id DESC
             LIMIT :limit""".formatted(ReviewEligibility.verifiedPurchaseSql("r.user_id", "r.product_id"));

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate snapshotTx;
    private final TransactionTemplate writeTx;
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;
    private final Duration debounce;
    private final Duration timeout;
    private final int maxSummaryChars;

    @Autowired
    public ReviewSummaryRequester(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                  RabbitTemplate rabbit, ObjectMapper json,
                                  @Value("${review-ai.request-debounce:5m}") Duration debounce,
                                  @Value("${review-ai.request-timeout:6h}") Duration timeout,
                                  @Value("${review-ai.max-summary-chars:1200}") int maxSummaryChars) {
        this.jdbc = jdbc;
        this.snapshotTx = new TransactionTemplate(transactionManager);
        this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshotTx.setReadOnly(true);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.rabbit = rabbit;
        this.json = json;
        this.debounce = debounce;
        this.timeout = timeout;
        this.maxSummaryChars = maxSummaryChars;
    }

    /**
     * Zamanı gelen ürünler için istek gönderir; gönderilen istek sayısını döner. Aynı anda tek tur çalışır
     * ({@link ReviewSummaryScheduler} turu ile elle çağrı çakışırsa ikincisi birincinin bitmesini bekler).
     */
    public synchronized int requestDue() {
        int sent = 0;
        try {
            List<Long> due = jdbc.queryForList(DUE_SQL, new MapSqlParameterSource()
                    .addValue("minText", ReviewSummaries.MIN_TEXT_REVIEWS)
                    .addValue("debounce", debounce.toSeconds())
                    .addValue("maxWait", MAX_WAIT.toSeconds())
                    .addValue("batch", BATCH), Long.class);
            for (long productId : due) {
                ReviewSummaryRequested command = snapshotTx.execute(status -> snapshot(productId));
                if (command == null) {
                    continue;
                }
                Boolean wasUrgent = markPending(productId, command);
                if (wasUrgent == null) {
                    continue; // anlık görüntüden sonra içerik değişti; sonraki tur güncelini gönderir
                }
                try {
                    publish(command);
                } catch (RuntimeException failure) {
                    // Kalan ürünler sonraki tura kalır.
                    if (wasUrgent) {
                        restoreUrgent(productId);
                    }
                    log.warn("Yorum özeti isteği gönderilemedi, sonraki turda yeniden denenecek: {}", describe(failure));
                    break;
                }
                markRequested(productId, command);
                sent++;
                log.info("Ürün {} için yorum özeti istendi (içerik sürümü {}, {} yorum)", productId,
                        command.data().contentVersion(), command.data().reviews().size());
            }
        } catch (RuntimeException failure) {
            log.warn("Yorum özeti istek turu tamamlanamadı, sonraki turda yeniden denenecek: {}", describe(failure));
        }
        return sent;
    }

    /** Tek tutarlı anlık görüntü (REPEATABLE READ). Ürün artık uygun değilse null. */
    private ReviewSummaryRequested snapshot(long productId) {
        MapSqlParameterSource params = new MapSqlParameterSource("productId", productId);
        List<Head> heads = jdbc.query("""
                SELECT p.name, s.content_version, s.text_count, s.rating_count, s.rating_sum,
                       s.count_1, s.count_2, s.count_3, s.count_4, s.count_5
                  FROM product_review_stats s JOIN products p ON p.id = s.product_id
                 WHERE s.product_id = :productId AND p.active""", params, (rs, i) -> {
            Map<String, Integer> distribution = new LinkedHashMap<>();
            for (int star = 1; star <= 5; star++) {
                distribution.put(String.valueOf(star), rs.getInt("count_" + star));
            }
            return new Head(rs.getString("name"), rs.getLong("content_version"), rs.getInt("text_count"),
                    rs.getInt("rating_count"), rs.getLong("rating_sum"), distribution);
        });
        if (heads.isEmpty()) {
            return null;
        }
        Head head = heads.getFirst();
        if (head.textCount() < ReviewSummaries.MIN_TEXT_REVIEWS || head.ratingCount() == 0 || head.contentVersion() < 1) {
            return null;
        }
        List<ReviewSummaryRequested.Review> reviews = jdbc.query(REVIEWS_SQL,
                params.addValue("limit", MAX_REVIEWS), (rs, i) -> new ReviewSummaryRequested.Review(
                        rs.getLong("id"), rs.getInt("rating"), rs.getString("body"),
                        ReviewSummaryRequested.time(rs.getTimestamp("created_at").toInstant()),
                        rs.getBoolean("edited"), rs.getInt("helpful_count"), rs.getBoolean("verified_purchase")));
        if (reviews.size() < ReviewSummaries.MIN_TEXT_REVIEWS) {
            return null;
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS); // mesajda ve DB'de aynı değer
        String name = head.name() == null || head.name().isBlank() ? "Ürün " + productId : head.name();
        BigDecimal average = BigDecimal.valueOf(head.ratingSum())
                .divide(BigDecimal.valueOf(head.ratingCount()), 2, RoundingMode.HALF_UP);
        ReviewSummaryRequested.Data data = new ReviewSummaryRequested.Data(productId, name, "tr",
                head.contentVersion(), ReviewSummaryRequested.time(now.plus(timeout)), maxSummaryChars,
                head.textCount(), average, head.distribution(), reviews);
        return ReviewSummaryRequested.of(UUID.randomUUID().toString(), now, data);
    }

    private void publish(ReviewSummaryRequested command) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(command.messageId());
        properties.setType(command.type());
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        Message message = new Message(json.writeValueAsBytes(command), properties);
        ConfirmedPublisher.send(rabbit, ReviewAiTopology.EXCHANGE, ReviewAiTopology.SUMMARY_REQUEST_ROUTING_KEY,
                message, CONFIRM_TIMEOUT_MS);
    }

    /**
     * Bu sürüm istendi. Anlık görüntüden sonra içerik yine değiştiyse (ör. admin gizlemesi) acil işareti korunur.
     * Daha yeni bir sürüm başka bir turda istenmişse dokunulmaz.
     */
    private void markRequested(long productId, ReviewSummaryRequested command) {
        long version = command.data().contentVersion();
        writeTx.executeWithoutResult(status -> jdbc.update("""
                UPDATE product_review_stats
                   SET summary_requested_version = :version,
                       summary_requested_at = now(),
                       summary_request_id = :requestId,
                       summary_request_expires_at = :expiresAt,
                       content_pending_since = CASE WHEN content_version > :version THEN now() END,
                       summary_urgent = CASE WHEN content_version > :version THEN summary_urgent ELSE false END
                 WHERE product_id = :productId AND summary_requested_version <= :version""",
                new MapSqlParameterSource()
                        .addValue("version", version)
                        .addValue("requestId", UUID.fromString(command.messageId()))
                        .addValue("expiresAt", Timestamp.from(Instant.parse(command.data().expiresAt())))
                        .addValue("productId", productId)));
    }

    /**
     * Yayından önce: istek kaydı, deneme anı; acil işareti silinir. Dönen değer işaretin önceki hâli; içerik sürümü
     * anlık görüntüden beri değiştiyse (ör. bir metin geri çekildi) hiçbir şey yazılmaz ve null döner.
     */
    private Boolean markPending(long productId, ReviewSummaryRequested command) {
        MapSqlParameterSource params = new MapSqlParameterSource("requestId", UUID.fromString(command.messageId()))
                .addValue("productId", productId)
                .addValue("version", command.data().contentVersion());
        return writeTx.execute(status -> {
            List<Boolean> urgent = jdbc.queryForList("""
                    SELECT summary_urgent FROM product_review_stats
                     WHERE product_id = :productId AND content_version = :version FOR UPDATE""", params, Boolean.class);
            if (urgent.isEmpty()) {
                return null;
            }
            jdbc.update("DELETE FROM review_summary_requests WHERE product_id = :productId "
                    + "AND sent_at < now() - interval '24 hours'", params);
            jdbc.update("INSERT INTO review_summary_requests (request_id, product_id, content_version) "
                    + "VALUES (:requestId, :productId, :version)", params);
            jdbc.update("""
                    UPDATE product_review_stats
                       SET summary_pending_request_id = :requestId,
                           summary_pending_at = now(),
                           summary_urgent = false
                     WHERE product_id = :productId""", params);
            return urgent.getFirst();
        });
    }

    private void restoreUrgent(long productId) {
        writeTx.executeWithoutResult(status -> jdbc.update(
                "UPDATE product_review_stats SET summary_urgent = true WHERE product_id = :productId",
                new MapSqlParameterSource("productId", productId)));
    }

    /** Yalnız hata ve nedenlerinin sınıf adları: hata metni (veritabanı, JSON) yorum metni içerebilir. */
    private static String describe(Throwable failure) {
        StringBuilder names = new StringBuilder(failure.getClass().getSimpleName());
        Throwable cause = failure.getCause();
        for (int depth = 0; cause != null && depth < 5; depth++, cause = cause.getCause()) {
            names.append(" <- ").append(cause.getClass().getSimpleName());
        }
        return names.toString();
    }

    private record Head(String name, long contentVersion, int textCount, int ratingCount, long ratingSum,
                        Map<String, Integer> distribution) {
    }
}
