package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.sarikaya.e_ticaret.payment.controller.PaymentController;
import com.sarikaya.e_ticaret.payment.events.PaymentBroker;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.ai.ReviewAiTopology;
import com.sarikaya.e_ticaret.review.ai.ReviewSummaryRequester;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.shipment.messaging.CargoTopology;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA, P13: yorum nesneleri uygulama ÇALIŞIRKEN silinir, sonra broker kapanıp açılır. Ödeme ve kargo etkilenmez;
 * istek işaretlenmez; nesneler geri gelince yorum dinleyicisi kendiliğinden bağlanır.
 */
@SpringBootTest(properties = {
        "spring.rabbitmq.listener.simple.auto-startup=true",
        "iyzico-service.url=http://127.0.0.1:1",
        "rabbitmq.monitor.password=",
        // Yalnız test için ("test-only-jwt-secret-not-for-production!!").
        "jwt.secret=dGVzdC1vbmx5LWp3dC1zZWNyZXQtbm90LWZvci1wcm9kdWN0aW9uISE=",
        "review-ai.request-debounce=0s",
})
class ReviewAiDeletedQueueQaIntegrationTest {
    private static final Network NETWORK = Network.newNetwork();
    private static final RabbitMQContainer RABBIT = RabbitTestBroker.container(NETWORK);
    private static final String REQUESTS_QUEUE = "review-ai.summary-requests";

    static {
        RABBIT.start();
        runScripts("sh /init/init-cargo-user.sh && sh /init/init-review-ai-user.sh && sh /init/init-app-users.sh");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class PostgresOnly {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:17-alpine");
        }
    }

    @DynamicPropertySource
    static void rabbit(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        registry.add("spring.rabbitmq.username", () -> RabbitTestBroker.BACKEND_USER);
        registry.add("spring.rabbitmq.password", () -> RabbitTestBroker.BACKEND_PASSWORD);
    }

    private static Connection admin;

    @Autowired private PaymentBroker broker;
    @Autowired private PaymentController payments;
    @Autowired private RabbitListenerEndpointRegistry listeners;
    @Autowired private ReviewSummaryRequester requester;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReviewStatsService stats;
    @Autowired private PlatformTransactionManager transactionManager;

    @AfterAll
    static void disconnect() throws Exception {
        if (admin != null && admin.isOpen()) {
            admin.close();
        }
    }

    @Test
    void deletedReviewObjectsAndBrokerRestartDoNotAffectPayments() throws Exception {
        admin = RabbitTestBroker.connect(RABBIT, RabbitTestBroker.ADMIN_USER, RabbitTestBroker.ADMIN_PASSWORD);
        await("bütün dinleyiciler bağlanmalı", this::coreConnected);
        await("yorum dinleyicisi bağlanmalı", () -> consumers(ReviewAiTopology.EVENTS_QUEUE) > 0);
        ReviewTestData data = new ReviewTestData(jdbc);
        long product = data.product();
        try {
            // 1) Çalışırken silinir.
            try (Channel ch = admin.createChannel()) {
                ch.queueDelete(ReviewAiTopology.EVENTS_QUEUE);
                ch.exchangeDelete(ReviewAiTopology.EXCHANGE);
            }
            for (int i = 0; i < 5; i++) {
                data.review(product, data.user("Yazan", "Kişi"), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED");
            }
            new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                stats.lockStats(product);
                stats.recompute(product);
            });
            for (int i = 0; i < 20; i++) { // dinleyicinin yeniden deneme hakları (3 x 5 sn) bu sürede tükenir
                assertDoesNotThrow(() -> requester.requestDue());
                Thread.sleep(1_000);
            }
            assertEquals(0L, requestedVersion(product));
            assertTrue(coreConnected(), "ödeme ve kargo dinleyicileri bağlı kalmalı");
            paymentListenerConsumes();
            broker.check();
            assertTrue(broker.isUp());
            assertTrue(payments.availability().available());

            // 2) Geri gelir.
            runScripts("sh /init/init-review-ai-user.sh");
            await("yorum dinleyicisi kendiliğinden bağlanmalı", () -> consumers(ReviewAiTopology.EVENTS_QUEUE) > 0);

            // 3) Broker kapanır: işaret değişmez; açılınca her şey döner, istek gider.
            admin.close();
            RABBIT.execInContainer("rabbitmqctl", "stop_app");
            assertDoesNotThrow(() -> requester.requestDue());
            assertEquals(0L, requestedVersion(product));
            RABBIT.execInContainer("rabbitmqctl", "start_app");
            admin = RabbitTestBroker.connect(RABBIT, RabbitTestBroker.ADMIN_USER, RabbitTestBroker.ADMIN_PASSWORD);
            await("dinleyiciler yeniden bağlanmalı", this::coreConnected);
            await("yorum dinleyicisi yeniden bağlanmalı", () -> consumers(ReviewAiTopology.EVENTS_QUEUE) > 0);
            paymentListenerConsumes();
            await("istek gitmeli", () -> {
                requester.requestDue();
                return requestedVersion(product) == 1L;
            });
            try (Channel ch = admin.createChannel()) {
                assertNotNull(ch.basicGet(REQUESTS_QUEUE, true));
            }
        } finally {
            data.cleanup();
        }
    }

    private boolean coreConnected() {
        return consumers(PaymentEventTopology.QUEUE) > 0 && consumers(CargoTopology.EVENTS_QUEUE) > 0;
    }

    /** Zorunlu alanları eksik ödeme olayı dinleyiciden geçip DLQ'ya düşer. */
    private void paymentListenerConsumes() throws Exception {
        String eventId = UUID.randomUUID().toString();
        try (Channel ch = admin.createChannel()) {
            ch.confirmSelect();
            ch.basicPublish(PaymentEventTopology.EXCHANGE, "payment.failed",
                    new AMQP.BasicProperties.Builder().messageId(eventId).build(), "{}".getBytes(StandardCharsets.UTF_8));
            ch.waitForConfirmsOrDie(5_000);
        }
        await("ödeme olayı DLQ'ya düşmeli", () -> {
            try (Channel ch = admin.createChannel()) {
                GetResponse dead = ch.basicGet(PaymentEventTopology.DEAD_LETTER_QUEUE, true);
                return dead != null && eventId.equals(dead.getProps().getMessageId());
            } catch (Exception e) {
                return false;
            }
        });
    }
    private long requestedVersion(long product) {
        return jdbc.queryForObject("SELECT summary_requested_version FROM product_review_stats WHERE product_id = ?",
                Long.class, product);
    }

    private static void runScripts(String command) {
        try (GenericContainer<?> init = new GenericContainer<>("curlimages/curl:8.17.0")) {
            init.withNetwork(NETWORK)
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-cargo-user.sh")),
                            "/init/init-cargo-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-review-ai-user.sh")),
                            "/init/init-review-ai-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-app-users.sh")),
                            "/init/init-app-users.sh")
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/sh", "-c", command))
                    .withEnv(Map.of(
                            "RABBITMQ_API", "http://" + RabbitTestBroker.RABBIT_ALIAS + ":15672/api",
                            "RABBITMQ_ADMIN_USER", RabbitTestBroker.ADMIN_USER,
                            "RABBITMQ_ADMIN_PASSWORD", RabbitTestBroker.ADMIN_PASSWORD,
                            "CARGO_USER", RabbitTestBroker.CARGO_USER,
                            "CARGO_PASSWORD", RabbitTestBroker.CARGO_PASSWORD,
                            "BACKEND_USER", RabbitTestBroker.BACKEND_USER,
                            "BACKEND_PASSWORD", RabbitTestBroker.BACKEND_PASSWORD,
                            "IYZICO_USER", RabbitTestBroker.IYZICO_USER,
                            "IYZICO_PASSWORD", RabbitTestBroker.IYZICO_PASSWORD))
                    .withEnv("PANEL_USER", RabbitTestBroker.PANEL_USER)
                    .withEnv("PANEL_PASSWORD", RabbitTestBroker.PANEL_PASSWORD)
                    .withEnv("REVIEW_AI_USER", RabbitTestBroker.REVIEW_AI_USER)
                    .withEnv("REVIEW_AI_PASSWORD", RabbitTestBroker.REVIEW_AI_PASSWORD)
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(3)));
            init.start();
            Long exitCode = init.getCurrentContainerInfo().getState().getExitCodeLong();
            if (exitCode == null || exitCode != 0) {
                throw new IllegalStateException("RabbitMQ kurulum betiği başarısız (çıkış " + exitCode + "): " + init.getLogs());
            }
        }
    }

    private static boolean exchangeExists(String name) throws Exception {
        Channel ch = admin.createChannel();
        try {
            ch.exchangeDeclarePassive(name);
            ch.close();
            return true;
        } catch (IOException notFound) {
            return false;
        }
    }

    private static boolean queueExists(String name) throws Exception {
        Channel ch = admin.createChannel();
        try {
            ch.queueDeclarePassive(name);
            ch.close();
            return true;
        } catch (IOException notFound) {
            return false;
        }
    }

    private static int consumers(String queue) {
        try (Channel ch = admin.createChannel()) {
            return ch.queueDeclarePassive(queue).getConsumerCount();
        } catch (Exception missing) {
            return 0;
        }
    }

    /** Dinleyicinin yeniden deneme aralığı 5 sn; 60 sn'ye kadar beklenir. */
    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError(what);
    }
}
