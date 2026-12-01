package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.sarikaya.e_ticaret.payment.controller.PaymentController;
import com.sarikaya.e_ticaret.payment.events.PaymentBroker;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.payment.outbox.OutboxMessage;
import com.sarikaya.e_ticaret.payment.outbox.OutboxMessageRepository;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.shipment.messaging.CargoTopology;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Topoloji eksikken (kurulum betikleri henüz çalışmamış) backend güvenli tarafta kalır ve betik çalışınca
 * kendiliğinden toparlanır:
 *  - uygulama ve dinleyiciler açılır (missing-queues-fatal=false), hiçbir şey tanımlanmaz;
 *  - PaymentBroker kapalıdır: 2D ödeme baştan "alınamıyor" denir ve kesinti uyarısı (payment.broker.up=0) yanar;
 *  - outbox satırı bekler, gönderilmeye bile çalışılmaz (veri kaybı yok);
 *  - betik çalışınca broker açık görünür, bekleyen satır gönderilir, dinleyiciler kuyruklara bağlanıp tüketir.
 *
 * Spring yönetici kullanıcıyla bağlanır (betik çalışmadan backend kullanıcısı yoktur). Yöneticinin tanımlama izni
 * olduğu hâlde exchange'in oluşmaması, backend'in gerçekten hiçbir şey tanımlamadığını gösterir.
 */
@SpringBootTest(properties = {
        "spring.rabbitmq.listener.simple.auto-startup=true",
        "iyzico-service.url=http://127.0.0.1:1",
        "rabbitmq.monitor.password=",
        // Yalnız test için ("test-only-jwt-secret-not-for-production!!").
        "jwt.secret=dGVzdC1vbmx5LWp3dC1zZWNyZXQtbm90LWZvci1wcm9kdWN0aW9uISE=",
})
class MissingTopologyIntegrationTest {
    private static final Network NETWORK = Network.newNetwork();
    private static final RabbitMQContainer RABBIT = RabbitTestBroker.container(NETWORK);

    static {
        RABBIT.start(); // betikler bilerek çalıştırılmaz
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
        registry.add("spring.rabbitmq.username", () -> RabbitTestBroker.ADMIN_USER);
        registry.add("spring.rabbitmq.password", () -> RabbitTestBroker.ADMIN_PASSWORD);
    }

    private static Connection admin;

    @Autowired private PaymentBroker broker;
    @Autowired private PaymentController payments;
    @Autowired private OutboxRelay relay;
    @Autowired private OutboxMessageRepository outbox;
    @Autowired private RabbitListenerEndpointRegistry listeners;
    @Autowired private MeterRegistry meters;

    @AfterAll
    static void disconnect() throws Exception {
        if (admin != null && admin.isOpen()) {
            admin.close();
        }
    }

    @Test
    void missingTopologyFailsSafeAndRecoversWhenScriptsRun() throws Exception {
        admin = RabbitTestBroker.connect(RABBIT, RabbitTestBroker.ADMIN_USER, RabbitTestBroker.ADMIN_PASSWORD);

        // 1) Topoloji yok: backend açıldı ama hiçbir şey tanımlamadı.
        assertFalse(exchangeExists(PaymentEventTopology.EXCHANGE), "backend exchange tanımlamamalı");
        assertFalse(exchangeExists(CargoTopology.EXCHANGE), "backend exchange tanımlamamalı");

        // 2) PaymentBroker kapalı: ödeme baştan reddedilir, kesinti uyarısı yanar.
        broker.check();
        assertFalse(broker.isUp());
        assertFalse(payments.availability().available());
        assertNotNull(payments.availability().unavailableSince());
        assertEquals(0.0, meters.get("payment.broker.up").gauge().value());

        // 3) Outbox satırı bekler; gönderilmeye çalışılmaz bile.
        UUID id = UUID.randomUUID();
        relay.enqueue(id, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY,
                "ChargeRequested", Map.of("test", "topoloji-yok"));
        relay.publishPending();
        OutboxMessage waiting = outbox.findById(id).orElseThrow();
        assertNull(waiting.getPublishedAt());
        assertEquals(0, waiting.getAttempts(), "broker kapalıyken yayın denenmemeli");

        // 4) Dinleyiciler durmadı (kuyruk yokken tekrar deniyor).
        assertTrue(listeners.getListenerContainer("payment-events").isRunning());
        assertTrue(listeners.getListenerContainer("shipment-events").isRunning());

        // 5) Betik çalışır; her şey kendiliğinden toparlanır.
        RabbitTestBroker.runInitScripts(NETWORK);

        await("broker açık görünmeli", () -> {
            broker.check();
            return broker.isUp();
        });
        assertTrue(payments.availability().available());

        await("bekleyen outbox satırı gönderilmeli", () -> {
            relay.publishPending();
            return outbox.findById(id).orElseThrow().getPublishedAt() != null;
        });
        try (Channel ch = admin.createChannel()) {
            GetResponse command = ch.basicGet(PaymentEventTopology.CHARGE_QUEUE, true);
            assertNotNull(command, "komut iyzico.charge-requests'e ulaşmalı");
            assertEquals(id.toString(), command.getProps().getMessageId());
        }
        outbox.deleteById(id);

        await("dinleyiciler kuyruklara bağlanmalı", () ->
                consumers(PaymentEventTopology.QUEUE) > 0 && consumers(CargoTopology.EVENTS_QUEUE) > 0);

        // Ödeme dinleyicisi gerçekten tüketiyor: zorunlu alanları eksik olay DLQ'ya gider (veritabanına dokunmaz).
        String eventId = UUID.randomUUID().toString();
        try (Channel ch = admin.createChannel()) {
            ch.confirmSelect();
            ch.basicPublish(PaymentEventTopology.EXCHANGE, "payment.failed",
                    new AMQP.BasicProperties.Builder().messageId(eventId).build(), "{}".getBytes(StandardCharsets.UTF_8));
            ch.waitForConfirmsOrDie(5_000);
        }
        GetResponse[] dead = new GetResponse[1];
        await("olay dinleyiciden geçip DLQ'ya düşmeli", () -> {
            try (Channel ch = admin.createChannel()) {
                dead[0] = ch.basicGet(PaymentEventTopology.DEAD_LETTER_QUEUE, true);
                return dead[0] != null;
            } catch (Exception e) {
                return false;
            }
        });
        assertEquals(eventId, dead[0].getProps().getMessageId());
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

    private static int consumers(String queue) {
        try (Channel ch = admin.createChannel()) {
            return ch.queueDeclarePassive(queue).getConsumerCount();
        } catch (Exception missing) {
            return 0;
        }
    }

    /** Dinleyicinin yeniden deneme aralığı 5 sn; ilk denemeler de başarısız olduğu için 60 sn'ye kadar beklenir. */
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
