package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.filter.ReviewContentFilter;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Bir mesajın işlenmesi StackOverflowError ile düşerse: işlem geri alınır, mesaj DLQ'ya gider, dinleyici durmaz ve
 * sonraki mesajı işler. Filtrenin kendisi artık taşmadığı için hata taklit filtreyle üretilir.
 */
@IntegrationTest
class ReviewAiListenerErrorIntegrationTest {
    private static final String DLQ = ReviewAiTopology.EVENTS_ROUTE.deadLetterQueue();

    @MockitoBean private ReviewContentFilter filter;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RabbitTemplate rabbit;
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
        data.sentRequest(UUID.fromString("6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10"), product, 1); // ReviewAiEventsTest.generated
        listeners.getListenerContainer("review-ai-events").start();
    }

    @AfterEach
    void tearDown() {
        listeners.getListenerContainer("review-ai-events").stop();
        data.cleanup();
    }

    @Test
    void stackOverflowRollsBackGoesToDlqAndTheNextMessageIsHandled() throws Exception {
        when(filter.check(any())).thenThrow(new StackOverflowError()).thenReturn(Set.of());
        String poison = UUID.randomUUID().toString();

        send(poison);
        Message dead = rabbit.receive(DLQ, 15_000);

        assertNotNull(dead, "mesaj DLQ'ya gitmeli");
        assertEquals(poison, dead.getMessageProperties().getMessageId());
        Object error = dead.getMessageProperties().getHeaders().get("x-error");
        assertTrue(String.valueOf(error).contains("StackOverflowError"), String.valueOf(error));
        assertEquals(0, processed(poison));
        assertEquals(0, stored());
        assertTrue(listeners.getListenerContainer("review-ai-events").isRunning());

        send(UUID.randomUUID().toString());
        for (int i = 0; i < 75 && stored() == 0; i++) {
            Thread.sleep(200);
        }
        assertEquals(1, stored());
    }

    private void send(String messageId) {
        String body = ReviewAiEventsTest.generated(n -> {
            n.put("messageId", messageId);
            ((ObjectNode) n.get("data")).put("productId", product).put("sourceContentVersion", 1);
        });
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(messageId);
        rabbit.send(ReviewAiTopology.EXCHANGE, ReviewAiTopology.GENERATED_ROUTING_KEY,
                new Message(body.getBytes(StandardCharsets.UTF_8), properties));
    }

    private int processed(String messageId) {
        return jdbc.queryForObject("SELECT count(*) FROM processed_messages WHERE message_id = ?", Integer.class, messageId);
    }

    private int stored() {
        return jdbc.queryForObject("SELECT count(*) FROM product_review_summaries WHERE product_id = ?",
                Integer.class, product);
    }
}
