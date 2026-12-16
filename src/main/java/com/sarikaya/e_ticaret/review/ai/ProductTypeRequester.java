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
 * Türü yapay zekâya sorulmamış ürünler için tür ister (adım 15). Durum ürün satırındadır, outbox yoktur (yorum
 * analizi isteğiyle aynı düzen):
 * <ul>
 *   <li>Admin tür seçmediyse ve şu anki ad için henüz yanıt gelmediyse ({@code product_type_name} ≠ ad) istek
 *       gider. Ürün eklenince ya da adı değişince kendiliğinden yakalanır; ürün koduna kanca gerekmez.</li>
 *   <li>Aynı ad için istek {@code timeout} içinde yinelenmez; yanıt gelmezse süre dolunca yeniden sorulur.</li>
 *   <li>Yayın başarısızsa işaret yazılmaz, tur durur, sonraki tur yeniden dener.</li>
 * </ul>
 * Kategorisi tür veren ürünler de sorulur: sonuç saklanır ama kategori türü önce gelir
 * ({@link com.sarikaya.e_ticaret.review.service.ProductTypes#resolve}); kategori sonradan değişirse tür hazırdır.
 */
@Component
public class ProductTypeRequester {
    private static final Logger log = LoggerFactory.getLogger(ProductTypeRequester.class);
    static final int BATCH = 50;
    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private static final String DUE_SQL = """
            SELECT id, name FROM products
             WHERE product_type_source IS DISTINCT FROM 'ADMIN'
               AND product_type_name IS DISTINCT FROM name
               AND (product_type_requested_name IS DISTINCT FROM name
                    OR product_type_requested_at <= now() - make_interval(secs => :timeout))
             ORDER BY id
             LIMIT :batch""";

    private final NamedParameterJdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;
    private final Duration timeout;

    public ProductTypeRequester(NamedParameterJdbcTemplate jdbc, RabbitTemplate rabbit, ObjectMapper json,
                                @Value("${review-ai.analysis.request-timeout:6h}") Duration timeout) {
        this.jdbc = jdbc;
        this.rabbit = rabbit;
        this.json = json;
        this.timeout = timeout;
    }

    /** Zamanı gelen ürünler için tür ister; gönderilen istek sayısını döner. */
    public synchronized int requestDue() {
        int sent = 0;
        try {
            List<Due> due = jdbc.query(DUE_SQL, new MapSqlParameterSource("timeout", timeout.toSeconds())
                    .addValue("batch", BATCH), (rs, i) -> new Due(rs.getLong("id"), rs.getString("name")));
            for (Due d : due) {
                Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
                ProductTypeRequested command = ProductTypeRequested.of(UUID.randomUUID().toString(), now,
                        new ProductTypeRequested.Data(d.id, d.name, ReviewSummaryRequested.time(now.plus(timeout))));
                try {
                    publish(command);
                } catch (RuntimeException failure) {
                    log.warn("Ürün türü isteği gönderilemedi, sonraki turda yeniden denenecek: {}",
                            failure.getClass().getSimpleName());
                    break;
                }
                jdbc.update("""
                        UPDATE products SET product_type_requested_name = :name, product_type_requested_at = now()
                         WHERE id = :id""", new MapSqlParameterSource("id", d.id).addValue("name", d.name));
                sent++;
            }
        } catch (RuntimeException failure) {
            log.warn("Ürün türü istek turu tamamlanamadı: {}", failure.getClass().getSimpleName());
        }
        if (sent > 0) {
            log.info("{} ürün için tür istendi", sent);
        }
        return sent;
    }

    private void publish(ProductTypeRequested command) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(command.messageId());
        properties.setType(command.type());
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        ConfirmedPublisher.send(rabbit, ReviewAiTopology.EXCHANGE, ReviewAiTopology.PRODUCT_TYPE_REQUEST_ROUTING_KEY,
                new Message(json.writeValueAsBytes(command), properties), CONFIRM_TIMEOUT_MS);
    }

    private record Due(long id, String name) {
    }
}
