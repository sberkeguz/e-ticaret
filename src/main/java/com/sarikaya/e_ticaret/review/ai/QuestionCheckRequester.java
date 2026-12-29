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
 * Ürün sorularını küfür ve konu modeline sorar ({@link ProductTypeRequester} ile aynı düzen; durum soru satırındadır,
 * outbox yoktur):
 * <ul>
 *   <li>Küfür puanı: yalnız PENDING ve puanı henüz gelmemiş sorular.</li>
 *   <li>Konular: bekleyen ya da yayındaki, konuları beklenen model sürümünden ({@code expectedModel}) gelmemiş sorular
 *       (yeni soru, konu özelliğinden önceki soru ya da model değişti). Reddedilen soru sorulmaz.</li>
 *   <li>Aynı soru {@code timeout} içinde yinelenmez; yanıt gelmezse süre dolunca yeniden sorulur.</li>
 *   <li>Yayın başarısızsa işaret yazılmaz, tur durur, sonraki tur yeniden dener.</li>
 * </ul>
 * Aç/kapat kuralı çağıranda ({@link ReviewAnalysisScheduler}). Soru metni loglanmaz.
 */
@Component
public class QuestionCheckRequester {
    private static final Logger log = LoggerFactory.getLogger(QuestionCheckRequester.class);
    static final int BATCH = 50;
    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private static final String DUE_SQL = """
            SELECT q.id, q.question, left(p.name, 150) AS product_name
              FROM product_questions q
              JOIN products p ON p.id = q.product_id
             WHERE ((q.status = 'PENDING' AND q.ai_checked_at IS NULL)
                    OR (q.status IN ('PENDING', 'PUBLISHED') AND q.topics_model IS DISTINCT FROM :expected))
               AND (q.ai_requested_at IS NULL OR q.ai_requested_at <= now() - make_interval(secs => :timeout))
             ORDER BY q.id
             LIMIT :batch""";

    private final NamedParameterJdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;
    private final Duration timeout;
    private final String expectedModel;

    public QuestionCheckRequester(NamedParameterJdbcTemplate jdbc, RabbitTemplate rabbit, ObjectMapper json,
                                  @Value("${review-ai.analysis.request-timeout:6h}") Duration timeout,
                                  @Value("${review-ai.questions.expected-model:kufur-v2+konu-v9}") String expectedModel) {
        this.jdbc = jdbc;
        this.rabbit = rabbit;
        this.json = json;
        this.timeout = timeout;
        this.expectedModel = expectedModel;
    }

    /** Zamanı gelen sorular için denetim ister; gönderilen istek sayısını döner. */
    public synchronized int requestDue() {
        int sent = 0;
        try {
            List<Due> due = jdbc.query(DUE_SQL, new MapSqlParameterSource("timeout", timeout.toSeconds())
                    .addValue("batch", BATCH).addValue("expected", expectedModel),
                    (rs, i) -> new Due(rs.getLong("id"), rs.getString("question"), rs.getString("product_name")));
            for (Due d : due) {
                Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
                QuestionCheckRequested command = QuestionCheckRequested.of(UUID.randomUUID().toString(), now,
                        new QuestionCheckRequested.Data(d.id, d.text, d.productName,
                                ReviewSummaryRequested.time(now.plus(timeout))));
                try {
                    publish(command);
                } catch (RuntimeException failure) {
                    log.warn("Soru denetimi isteği gönderilemedi, sonraki turda yeniden denenecek: {}",
                            failure.getClass().getSimpleName());
                    break;
                }
                jdbc.update("UPDATE product_questions SET ai_requested_at = now() WHERE id = :id",
                        new MapSqlParameterSource("id", d.id));
                sent++;
            }
        } catch (RuntimeException failure) {
            log.warn("Soru denetimi istek turu tamamlanamadı: {}", failure.getClass().getSimpleName());
        }
        if (sent > 0) {
            log.info("{} soru küfür ve konu denetimine gönderildi", sent);
        }
        return sent;
    }

    private void publish(QuestionCheckRequested command) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(command.messageId());
        properties.setType(command.type());
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        ConfirmedPublisher.send(rabbit, ReviewAiTopology.EXCHANGE, ReviewAiTopology.QUESTION_CHECK_ROUTING_KEY,
                new Message(json.writeValueAsBytes(command), properties), CONFIRM_TIMEOUT_MS);
    }

    private record Due(long id, String text, String productName) {
    }
}
