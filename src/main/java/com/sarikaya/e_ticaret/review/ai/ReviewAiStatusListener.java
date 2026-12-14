package com.sarikaya.e_ticaret.review.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Servisin bildirdiği aç/kapat durumunu okur. Bildirim 5 sn'de bir yinelenir; tanınmayan mesaj yok sayılır (yeniden
 * deneme ve DLQ yoktur). Kuyruk yoksa dinleyici missing-queues-fatal=false ile bekler.
 */
@Component
@ConditionalOnProperty(name = "review-ai.power-button", havingValue = "true")
public class ReviewAiStatusListener {
    private static final Logger log = LoggerFactory.getLogger(ReviewAiStatusListener.class);

    private final ReviewAiPower power;
    private final ObjectMapper json;

    public ReviewAiStatusListener(ReviewAiPower power, ObjectMapper json) {
        this.power = power;
        this.json = json;
    }

    @RabbitListener(id = "review-ai-status", queues = ReviewAiTopology.STATUS_QUEUE)
    public void onMessage(Message message) {
        try {
            JsonNode body = json.readTree(message.getBody());
            if (!ReviewAiTopology.STATUS_REPORTED_TYPE.equals(body.path("type").asString(""))
                    || body.path("version").asInt(0) != 1) {
                throw new IllegalArgumentException("tür");
            }
            power.reported(ReviewAiPower.Reported.valueOf(body.path("data").path("state").asString("")));
        } catch (RuntimeException failure) {
            log.warn("Tanınmayan yapay zekâ durum bildirimi yok sayıldı: {}", failure.getClass().getSimpleName());
        }
    }
}
