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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA, P13: sözleşmeye uyan ama içerik filtresinin yığınını taşıran özet. Error dinleyicide yakalanmaz; beklenen:
 * mesaj kaydedilir ya da DLQ'ya gider, dinleyici çalışmaya devam eder.
 */
@IntegrationTest
class ReviewAiPoisonSummaryQaIntegrationTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private RabbitMQContainer rabbitContainer;
    @Autowired private RabbitListenerEndpointRegistry listeners;
    @Autowired private ReviewStatsService stats;
    @Autowired private PlatformTransactionManager transactionManager;

    private AbstractMessageListenerContainer container;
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
        container = (AbstractMessageListenerContainer) listeners.getListenerContainer("review-ai-events");
        container.start();
    }

    @AfterEach
    void tearDown() {
        container.stop();
        while (rabbit.receive(ReviewAiTopology.EVENTS_QUEUE) != null) {
            // geri dönen zehirli mesaj sonraki testlere kalmasın
        }
        while (rabbit.receive(ReviewAiTopology.EVENTS_ROUTE.deadLetterQueue()) != null) {
            // aynı
        }
        data.cleanup();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1-", "a."})
    void contractValidSummaryNeverStopsTheListener(String unit) throws Exception {
        String messageId = UUID.randomUUID().toString();
        String body = ReviewAiEventsTest.generated(n -> {
            n.put("messageId", messageId);
            ((ObjectNode) n.get("data")).put("productId", product).put("sourceContentVersion", 1)
                    .put("summary", unit.repeat(2000));
        });
        data.sentRequest(UUID.fromString(tools.jackson.databind.json.JsonMapper.builder().build().readTree(body)
                .get("data").get("requestId").asString()), product, 1);
        try (Connection connection = RabbitTestBroker.connect(rabbitContainer, RabbitTestBroker.REVIEW_AI_USER,
                RabbitTestBroker.REVIEW_AI_PASSWORD); Channel channel = connection.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish(ReviewAiTopology.EXCHANGE, ReviewAiTopology.GENERATED_ROUTING_KEY,
                    new AMQP.BasicProperties.Builder().messageId(messageId).contentType("application/json")
                            .deliveryMode(2).build(), body.getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie(5_000);
        }

        boolean handled = false;
        for (int i = 0; i < 75 && !handled; i++) {
            handled = stored() || rabbit.receive(ReviewAiTopology.EVENTS_ROUTE.deadLetterQueue()) != null;
            Thread.sleep(200);
        }
        boolean consumed = handled;
        boolean running = container.isRunning();
        container.stop();
        Integer waiting = rabbit.execute(ch -> ch.queueDeclarePassive(ReviewAiTopology.EVENTS_QUEUE).getMessageCount());
        assertAll(
                () -> assertTrue(consumed, "mesaj kaydedilmeli ya da DLQ'ya gitmeli"),
                () -> assertTrue(running, "yorum dinleyicisi çalışmaya devam etmeli"),
                () -> assertEquals(0, waiting, "zehirli mesaj kuyruğun başında kalmamalı"));
    }
    private boolean stored() {
        return jdbc.queryForObject("SELECT count(*) FROM product_review_summaries WHERE product_id = ?",
                Integer.class, product) == 1;
    }
}
