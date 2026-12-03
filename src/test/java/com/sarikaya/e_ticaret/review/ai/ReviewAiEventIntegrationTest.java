package com.sarikaya.e_ticaret.review.ai;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.messaging.RabbitTestBroker;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * P13 uçtan uca: review-ai-service kendi kullanıcısıyla (review_ai, P11 betikleri) "reviews" exchange'ine yayınlar,
 * backend dinleyicisi backend.review-ai-events'ten okur. Geçerli özet kaydedilir; bozuk ya da türü routing key ile
 * çelişen mesaj backend.review-ai-events.dlq'ya gider.
 */
@IntegrationTest
class ReviewAiEventIntegrationTest {
    private static final String DLQ = ReviewAiTopology.EVENTS_ROUTE.deadLetterQueue();

    @Autowired private JdbcTemplate jdbc;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private RabbitMQContainer rabbitContainer;
    @Autowired private RabbitListenerEndpointRegistry listeners;
    @Autowired private ReviewStatsService stats;
    @Autowired private PlatformTransactionManager transactionManager;

    private ReviewTestData data;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
        for (int i = 0; i < 5; i++) {
            data.review(product, data.user("Yazan", "Kişi"), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED");
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
        while (rabbit.receive(DLQ) != null) {
            // önceki testlerden kalanlar
        }
        listeners.getListenerContainer("review-ai-events").start();
    }

    @AfterEach
    void tearDown() {
        listeners.getListenerContainer("review-ai-events").stop();
        data.cleanup();
    }

    @Test
    void summaryPublishedByTheAiServiceIsStored() throws Exception {
        String body = ReviewAiEventsTest.generated(n -> ((tools.jackson.databind.node.ObjectNode) n.get("data"))
                .put("productId", product).put("sourceContentVersion", 1))
                .replace("70cf1662-0ea4-53af-be8d-382a7662889d", UUID.randomUUID().toString());
        data.sentRequest(UUID.fromString(tools.jackson.databind.json.JsonMapper.builder().build().readTree(body)
                .get("data").get("requestId").asString()), product, 1);

        publishAsReviewAi(ReviewAiTopology.GENERATED_ROUTING_KEY, body);

        await("özet kaydedilmeli", () -> jdbc.queryForObject(
                "SELECT count(*) FROM product_review_summaries WHERE product_id = ?", Integer.class, product) == 1);
        assertEquals(Boolean.FALSE, jdbc.queryForObject(
                "SELECT suppressed FROM product_review_summaries WHERE product_id = ?", Boolean.class, product));
    }

    @Test
    void brokenMessageGoesToTheDeadLetterQueue() throws Exception {
        String messageId = UUID.randomUUID().toString();
        publishAsReviewAi(ReviewAiTopology.GENERATED_ROUTING_KEY, "{bozuk", messageId);

        Message dead = awaitDeadLetter();
        assertEquals(messageId, dead.getMessageProperties().getMessageId());
    }

    @Test
    void typeThatContradictsTheRoutingKeyGoesToTheDeadLetterQueue() throws Exception {
        String messageId = UUID.randomUUID().toString();
        String body = ReviewAiEventsTest.generated(n -> ((tools.jackson.databind.node.ObjectNode) n.get("data"))
                .put("productId", product).put("sourceContentVersion", 1))
                .replace("70cf1662-0ea4-53af-be8d-382a7662889d", messageId);

        publishAsReviewAi(ReviewAiTopology.FAILED_ROUTING_KEY, body, messageId);

        assertEquals(messageId, awaitDeadLetter().getMessageProperties().getMessageId());
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM product_review_summaries WHERE product_id = ?", Integer.class, product));
    }

    private void publishAsReviewAi(String routingKey, String body) throws Exception {
        publishAsReviewAi(routingKey, body, null);
    }

    private void publishAsReviewAi(String routingKey, String body, String messageId) throws Exception {
        try (Connection connection = RabbitTestBroker.connect(rabbitContainer, RabbitTestBroker.REVIEW_AI_USER,
                RabbitTestBroker.REVIEW_AI_PASSWORD); Channel channel = connection.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish(ReviewAiTopology.EXCHANGE, routingKey,
                    new AMQP.BasicProperties.Builder().messageId(messageId).contentType("application/json")
                            .deliveryMode(2).build(),
                    body.getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie(5_000);
        }
    }

    private Message awaitDeadLetter() throws InterruptedException {
        Message[] dead = new Message[1];
        await("mesaj DLQ'ya düşmeli", () -> (dead[0] = rabbit.receive(DLQ)) != null);
        assertNotNull(dead[0]);
        return dead[0];
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 150; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError(what);
    }
}
