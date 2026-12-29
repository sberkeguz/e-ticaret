package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.messaging.ConfirmedPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Yorum analizi ve konu keşfi isteklerini gönderir. Durum yorum satırındadır, ayrı outbox yoktur:
 * <ul>
 *   <li>Yayındaki metinli bir yorumun şu anki imzası (md5(puan:metin)) analiz edilenden farklıysa ve bu imza henüz
 *       istenmediyse (ya da istenip {@code timeout} içinde yanıt gelmediyse) istek gider. Yorum yazılınca,
 *       düzenlenince ya da gizlenip geri açılınca kendiliğinden yakalanır; yorum koduna kanca gerekmez.</li>
 *   <li>Yeniden inceleme işareti ({@code analysis_rerun_since}, yeni model gelince migration koyar) olan yorum, metni
 *       değişmemiş olsa da gönderilir: son istek işaretten önceyse hemen, değilse {@code timeout} sonra. Handler
 *       işareti yalnız beklenen model sürümünün sonucunda kaldırır; eski sürüm yanıtlarsa istek yalnız zaman aşımıyla
 *       yinelenir, döngü olmaz.</li>
 *   <li>Yayın başarısızsa (broker kapalı, kuyruk dolu) işaret yazılmaz, tur durur, sonraki tur yeniden dener.
 *       İşaretten önce çökme isteği bir kez daha gönderir; zararsızdır (yanıt imzayla eşleşir).</li>
 * </ul>
 * Gövdede yazar bilgisi yoktur. Yorum metni loga yazılmaz.
 */
@Component
public class ReviewAnalysisRequester {
    private static final Logger log = LoggerFactory.getLogger(ReviewAnalysisRequester.class);
    static final int BATCH = 50;
    public static final int MIN_CLUSTER_SIZE = 50;
    static final int MAX_DISCOVERY_REVIEWS = 2000;
    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private static final String DUE_SQL = """
            SELECT r.id, r.product_id, r.rating, r.body, md5(r.rating || ':' || r.body) AS input,
                   left(p.name, 150) AS product_name
              FROM product_reviews r
              JOIN products p ON p.id = r.product_id
             WHERE r.status = 'PUBLISHED' AND r.body IS NOT NULL
               AND (r.analysis_input IS DISTINCT FROM md5(r.rating || ':' || r.body) OR r.analysis_rerun_since IS NOT NULL)
               AND (r.analysis_requested_input IS DISTINCT FROM md5(r.rating || ':' || r.body)
                    OR r.analysis_requested_at <= now() - make_interval(secs => :timeout)
                    OR r.analysis_requested_at < r.analysis_rerun_since)
             ORDER BY r.id
             LIMIT :batch""";

    private final NamedParameterJdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;
    private final Duration timeout;

    public ReviewAnalysisRequester(NamedParameterJdbcTemplate jdbc, RabbitTemplate rabbit, ObjectMapper json,
                                   @Value("${review-ai.analysis.request-timeout:6h}") Duration timeout) {
        this.jdbc = jdbc;
        this.rabbit = rabbit;
        this.json = json;
        this.timeout = timeout;
    }

    /** Zamanı gelen yorumlar için analiz ister; gönderilen istek sayısını döner. */
    public synchronized int requestDue() {
        int sent = 0;
        try {
            List<Due> due = jdbc.query(DUE_SQL, new MapSqlParameterSource("timeout", timeout.toSeconds())
                    .addValue("batch", BATCH), (rs, i) -> new Due(rs.getLong("id"), rs.getLong("product_id"),
                    rs.getInt("rating"), rs.getString("body"), rs.getString("input"), rs.getString("product_name")));
            for (Due d : due) {
                Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
                ReviewAnalysisRequested.Analyze command = ReviewAnalysisRequested.Analyze.of(
                        UUID.randomUUID().toString(), now, new ReviewAnalysisRequested.Analyze.Data(
                                d.id, d.productId, d.input, d.rating, d.body, d.productName,
                                ReviewSummaryRequested.time(now.plus(timeout))));
                try {
                    publish(command, ReviewAiTopology.ANALYSIS_REQUEST_ROUTING_KEY, command.messageId(), command.type());
                } catch (RuntimeException failure) {
                    log.warn("Yorum analizi isteği gönderilemedi, sonraki turda yeniden denenecek: {}",
                            failure.getClass().getSimpleName());
                    break;
                }
                jdbc.update("""
                        UPDATE product_reviews SET analysis_requested_input = :input, analysis_requested_at = now()
                         WHERE id = :id""", new MapSqlParameterSource("id", d.id).addValue("input", d.input));
                sent++;
            }
        } catch (RuntimeException failure) {
            log.warn("Yorum analizi istek turu tamamlanamadı: {}", failure.getClass().getSimpleName());
        }
        if (sent > 0) {
            log.info("{} yorum için analiz istendi", sent);
        }
        return sent;
    }

    /**
     * Hiçbir açık ya da önerilmiş konuya girmeyen, analiz edilmiş yayındaki yorumlar en az {@link #MIN_CLUSTER_SIZE}
     * ise konu keşfi ister (en yeni {@link #MAX_DISCOVERY_REVIEWS}). Gönderildiyse true.
     */
    public synchronized boolean requestDiscovery() {
        try {
            List<ReviewAnalysisRequested.Discover.Review> reviews = jdbc.query("""
                    SELECT r.id, coalesce(c.name, '') AS product_type, r.body
                      FROM product_reviews r
                      JOIN products p ON p.id = r.product_id
                      LEFT JOIN categories c ON c.id = p.category_id
                     WHERE r.status = 'PUBLISHED' AND r.body IS NOT NULL
                       AND r.analysis_input = md5(r.rating || ':' || r.body)
                       AND NOT EXISTS (SELECT 1 FROM product_review_topics pt
                                         JOIN review_topics t ON t.id = pt.topic_id
                                        WHERE pt.review_id = r.id AND t.status IN ('ACTIVE', 'PROPOSED'))
                     ORDER BY r.id DESC
                     LIMIT :limit""", new MapSqlParameterSource("limit", MAX_DISCOVERY_REVIEWS),
                    (rs, i) -> new ReviewAnalysisRequested.Discover.Review(rs.getLong("id"),
                            rs.getString("product_type"), rs.getString("body")));
            if (reviews.size() < MIN_CLUSTER_SIZE) {
                return false;
            }
            List<String> existing = jdbc.queryForList(
                    "SELECT name FROM review_topics WHERE status <> 'CLOSED' ORDER BY id",
                    new MapSqlParameterSource(), String.class);
            ReviewAnalysisRequested.Discover command = ReviewAnalysisRequested.Discover.of(UUID.randomUUID().toString(),
                    Instant.now().truncatedTo(ChronoUnit.MILLIS),
                    new ReviewAnalysisRequested.Discover.Data(MIN_CLUSTER_SIZE, existing, reviews));
            publish(command, ReviewAiTopology.TOPIC_DISCOVERY_ROUTING_KEY, command.messageId(), command.type());
            log.info("Konu keşfi istendi ({} yorum)", reviews.size());
            return true;
        } catch (RuntimeException failure) {
            log.warn("Konu keşfi istenemedi, yarın yeniden denenecek: {}", failure.getClass().getSimpleName());
            return false;
        }
    }

    private void publish(Object command, String routingKey, String messageId, String type) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(messageId);
        properties.setType(type);
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        ConfirmedPublisher.send(rabbit, ReviewAiTopology.EXCHANGE, routingKey,
                new Message(json.writeValueAsBytes(command), properties), CONFIRM_TIMEOUT_MS);
    }

    private record Due(long id, long productId, int rating, String body, String input, String productName) {
    }
}
