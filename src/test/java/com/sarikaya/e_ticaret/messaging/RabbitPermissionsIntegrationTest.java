package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.ShutdownSignalException;
import com.sarikaya.e_ticaret.payment.events.DeadLetters;
import com.sarikaya.e_ticaret.payment.events.MessageRetries;
import com.sarikaya.e_ticaret.payment.events.PaymentBroker;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.payment.outbox.OutboxMessageRepository;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.shipment.messaging.CargoTopology;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.ADMIN_PASSWORD;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.ADMIN_USER;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.BACKEND_PASSWORD;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.BACKEND_USER;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.CARGO_PASSWORD;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.CARGO_USER;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.IYZICO_PASSWORD;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.IYZICO_USER;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.PANEL_PASSWORD;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.PANEL_USER;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Servislerin RabbitMQ kullanıcıları ve dar izinleri (docker/rabbitmq/init-app-users.sh).
 * Compose'daki gibi önce init-cargo-user.sh ve init-review-ai-user.sh, sonra init-app-users.sh (yorum ve uygulama
 * betikleri iki kez: tekrar çalıştırılabilir olmalı)
 * curl kapsayıcısında gerçek betiklerle çalışır. Backend Spring bağlamı "backend" kullanıcısıyla bağlanır;
 * böylece uygulamanın kendi kodu (topoloji doğrulama, outbox, tekrar deneme, DLQ, ölçümler) bu izinlerle denenir.
 * Topolojiyi yalnızca betikler kurar (RabbitTestBroker); backend hiçbir şey tanımlamaz.
 * Yasak her işlemde RabbitMQ kanalı 403 (ACCESS_REFUSED) ile kapatmalıdır.
 *
 * Bilerek @IntegrationTest kullanılmaz: oradaki RabbitMQ @ServiceConnection'ı yönetici kullanıcıyla bağlanır.
 */
@SpringBootTest(properties = {
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "iyzico-service.url=http://127.0.0.1:1",
        // Yalnız test için ("test-only-jwt-secret-not-for-production!!").
        "jwt.secret=dGVzdC1vbmx5LWp3dC1zZWNyZXQtbm90LWZvci1wcm9kdWN0aW9uISE=",
})
class RabbitPermissionsIntegrationTest {
    private static final Network NETWORK = Network.newNetwork();
    private static final RabbitMQContainer RABBIT = RabbitTestBroker.container(NETWORK);

    static {
        RABBIT.start();
        RabbitTestBroker.runInitScripts(NETWORK);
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
    static void backendRabbitUser(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        registry.add("spring.rabbitmq.username", () -> BACKEND_USER);
        registry.add("spring.rabbitmq.password", () -> BACKEND_PASSWORD);
        // Okuma izni olmayan kuyrukların boyu yönetim API'sinden salt okunur panel kullanıcısıyla okunur.
        registry.add("rabbitmq.management.url", RABBIT::getHttpUrl);
        registry.add("rabbitmq.monitor.username", () -> PANEL_USER);
        registry.add("rabbitmq.monitor.password", () -> PANEL_PASSWORD);
    }

    private static Connection admin;
    private static Connection backend;
    private static Connection iyzico;
    private static Connection cargo;

    @Autowired private PaymentBroker broker;
    @Autowired private OutboxRelay relay;
    @Autowired private OutboxMessageRepository outbox;
    @Autowired private MessageRetries retries;
    @Autowired private DeadLetters deadLetters;
    @Autowired private MeterRegistry meters;
    @Autowired private RabbitListenerEndpointRegistry listeners;

    @BeforeAll
    static void connect() throws Exception {
        admin = connect(ADMIN_USER, ADMIN_PASSWORD);
        backend = connect(BACKEND_USER, BACKEND_PASSWORD);
        iyzico = connect(IYZICO_USER, IYZICO_PASSWORD);
        cargo = connect(CARGO_USER, CARGO_PASSWORD);
    }

    @AfterAll
    static void disconnect() throws Exception {
        for (Connection connection : new Connection[]{admin, backend, iyzico, cargo}) {
            if (connection != null && connection.isOpen()) {
                connection.close();
            }
        }
    }

    @BeforeEach
    void emptyQueues() throws Exception {
        try (Channel channel = admin.createChannel()) {
            for (String queue : new String[]{
                    PaymentEventTopology.QUEUE, PaymentEventTopology.DEAD_LETTER_QUEUE, PaymentEventTopology.CHARGE_QUEUE,
                    PaymentEventTopology.retryQueue(1), CargoTopology.EVENTS_QUEUE, CargoTopology.EVENTS_DEAD_LETTER_QUEUE,
                    CargoTopology.EVENTS_ROUTE.retryQueue(1), CargoTopology.SHIPMENT_REQUESTS_QUEUE}) {
                channel.queuePurge(queue);
            }
        }
    }

    // ---- Backend: izin verilenler -------------------------------------------------------------

    /** Backend tanım yapmaz; betiklerin kurduğu topolojiyi kendi dar izinleriyle (passive) doğrulayıp açık sayar. */
    @Test
    void backendVerifiesScriptTopologyWithItsOwnUser() throws Exception {
        broker.check();
        assertTrue(broker.isUp(), "betiklerin kurduğu topoloji backend kullanıcısıyla doğrulanabilmeli");
        try (Channel channel = backend.createChannel()) {
            assertDoesNotThrow(() -> BrokerTopology.verify(channel));
        }
    }

    @Test
    void outboxPaymentCommandReachesIyzicoChargeRequests() throws Exception {
        UUID id = UUID.randomUUID();
        relay.enqueue(id, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY,
                "ChargeRequested", Map.of("test", "yetki"));
        awaitPublished(id);

        GetResponse got = await(iyzico, PaymentEventTopology.CHARGE_QUEUE);
        assertEquals(id.toString(), got.getProps().getMessageId());
        outbox.deleteById(id);
    }

    @Test
    void outboxCargoCommandReachesCargoShipmentRequests() throws Exception {
        UUID id = UUID.randomUUID();
        relay.enqueue(id, CargoTopology.EXCHANGE, CargoTopology.SHIPMENT_CREATE_ROUTING_KEY,
                "ShipmentRequested", Map.of("messageId", id.toString()));
        awaitPublished(id);

        GetResponse got = await(cargo, CargoTopology.SHIPMENT_REQUESTS_QUEUE);
        assertEquals(id.toString(), got.getProps().getMessageId());
        outbox.deleteById(id);
    }

    @Test
    void messageRetriesWriteRetryAndDeadLetterQueuesWithConfirm() throws Exception {
        String retryId = UUID.randomUUID().toString();
        retries.handleFailure(message(retryId), new RuntimeException("geçici"), true);
        assertEquals(retryId, await(admin, PaymentEventTopology.retryQueue(1)).getProps().getMessageId());

        String deadId = UUID.randomUUID().toString();
        retries.handleFailure(message(deadId), new RuntimeException("kalıcı"), false);
        assertEquals(deadId, await(admin, PaymentEventTopology.DEAD_LETTER_QUEUE).getProps().getMessageId());

        String shipmentRetryId = UUID.randomUUID().toString();
        retries.handleFailure(message(shipmentRetryId), new RuntimeException("geçici"), true, CargoTopology.EVENTS_ROUTE);
        assertEquals(shipmentRetryId, await(admin, CargoTopology.EVENTS_ROUTE.retryQueue(1)).getProps().getMessageId());

        String shipmentDeadId = UUID.randomUUID().toString();
        retries.handleFailure(message(shipmentDeadId), new RuntimeException("kalıcı"), false, CargoTopology.EVENTS_ROUTE);
        assertEquals(shipmentDeadId, await(admin, CargoTopology.EVENTS_DEAD_LETTER_QUEUE).getProps().getMessageId());
    }

    @Test
    void deadLettersCountListAndReplayWork() throws Exception {
        String id = UUID.randomUUID().toString();
        try (Channel channel = admin.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish("", PaymentEventTopology.DEAD_LETTER_QUEUE,
                    new AMQP.BasicProperties.Builder().messageId(id).build(), "{}".getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie(5_000);
        }

        assertEquals(1, deadLetters.count());
        assertEquals(id, deadLetters.list().getFirst().messageId());
        // Geri koyma (basic.nack) yanıtsızdır; sayı kısa bir süre sonra güncellenir.
        awaitDeadLetterCount(1);

        assertTrue(deadLetters.replay(id));
        awaitDeadLetterCount(0);
        // Tekrar işlemeye giden mesajı backend kendi kuyruğundan okuyabilir.
        assertEquals(id, await(backend, PaymentEventTopology.QUEUE).getProps().getMessageId());
    }

    /**
     * Okuyabildiği kuyruğu backend passive declare ile, okuyamadıklarını (cargo DLQ'su, *.unrouted) yönetim API'sinden
     * panel kullanıcısıyla ölçer. Yeni kuyrukta API istatistiği birkaç saniye gecikir; o yüzden beklenir.
     */
    @Test
    void healthMetricsReadQueueDepths() throws Exception {
        assertFalse(Double.isNaN(meters.get("shipment.events.dead_letters").gauge().value()));
        assertFalse(Double.isNaN(meters.get("payment.events.dead_letters").gauge().value()));
        for (String gauge : new String[]{"shipment.commands.dead_letters", "shipment.unrouted.messages",
                "payment.unrouted.messages"}) {
            double value = Double.NaN;
            for (int i = 0; i < 100 && Double.isNaN(value); i++) {
                value = meters.get(gauge).gauge().value();
                if (Double.isNaN(value)) {
                    Thread.sleep(200);
                }
            }
            assertFalse(Double.isNaN(value), gauge + " okunamadı");
        }
    }

    @Test
    void listenerConsumesPaymentEventPublishedByIyzico() throws Exception {
        String id = UUID.randomUUID().toString();
        listeners.getListenerContainer("payment-events").start();
        try {
            try (Channel channel = iyzico.createChannel()) {
                channel.confirmSelect();
                // Zorunlu alanları eksik olay: dinleyici okur ve doğrudan DLQ'ya yazar (veritabanına dokunmaz).
                channel.basicPublish(PaymentEventTopology.EXCHANGE, "payment.failed",
                        new AMQP.BasicProperties.Builder().messageId(id).build(), "{}".getBytes(StandardCharsets.UTF_8));
                channel.waitForConfirmsOrDie(5_000);
            }
            assertEquals(id, await(admin, PaymentEventTopology.DEAD_LETTER_QUEUE).getProps().getMessageId());
        } finally {
            listeners.getListenerContainer("payment-events").stop();
        }
    }

    @Test
    void cargoEventReachesBackendShipmentEvents() throws Exception {
        try (Channel channel = cargo.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish(CargoTopology.EXCHANGE, "shipment.created", null, "{}".getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie(5_000);
        }
        assertNotNull(await(backend, CargoTopology.EVENTS_QUEUE));
    }

    // ---- Backend: yasaklar (her biri kanalı 403 ile kapatmalı) ----------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"payment.succeeded", "payment.failed", "payment.extra_charged"})
    void backendCannotForgePaymentEvents(String routingKey) throws Exception {
        assertAccessRefused(backend, channel ->
                channel.basicPublish(PaymentEventTopology.EXCHANGE, routingKey, null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void backendCannotForgeShipmentEvents() throws Exception {
        assertAccessRefused(backend, channel ->
                channel.basicPublish(CargoTopology.EXCHANGE, "shipment.delivered", null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void backendCannotReadCardCommands() throws Exception {
        assertAccessRefused(backend, channel -> channel.basicGet(PaymentEventTopology.CHARGE_QUEUE, false));
    }

    @Test
    void backendCannotDeclareUnknownQueue() throws Exception {
        assertAccessRefused(backend, channel -> channel.queueDeclare("evil", true, false, false, null));
    }

    @Test
    void backendCannotBindItsQueueToEveryPaymentKey() throws Exception {
        assertAccessRefused(backend, channel ->
                channel.queueBind(PaymentEventTopology.QUEUE, PaymentEventTopology.EXCHANGE, "#"));
    }

    // ---- Panel kullanıcısı (yönetim arayüzü, salt okunur) ---------------------------------------

    @Test
    void panelSeesQueuesIncludingDeadLetterQueues() throws Exception {
        HttpResponse<String> response = panel("GET", "/api/queues/%2F", null);
        assertEquals(200, response.statusCode());
        for (String queue : new String[]{PaymentEventTopology.DEAD_LETTER_QUEUE, CargoTopology.EVENTS_DEAD_LETTER_QUEUE,
                CargoTopology.SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE, "backend.review-ai-events.dlq",
                "review-ai.summary-requests.dlq"}) {
            assertTrue(response.body().contains("\"name\":\"" + queue + "\""), queue + " panelde görünmeli");
        }
    }

    @Test
    void panelCannotReadMessages() throws Exception {
        HttpResponse<String> response = panel("POST", "/api/queues/%2F/" + PaymentEventTopology.DEAD_LETTER_QUEUE + "/get",
                "{\"count\":1,\"ackmode\":\"ack_requeue_true\",\"encoding\":\"auto\"}");
        assertRefusedHttp(response, 401, "read access to queue '" + PaymentEventTopology.DEAD_LETTER_QUEUE + "'");
    }

    @Test
    void panelCannotPublish() throws Exception {
        HttpResponse<String> response = panel("POST", "/api/exchanges/%2F/" + PaymentEventTopology.EXCHANGE + "/publish",
                "{\"properties\":{},\"routing_key\":\"payment.succeeded\",\"payload\":\"{}\",\"payload_encoding\":\"string\"}");
        assertRefusedHttp(response, 400, "write access to exchange '" + PaymentEventTopology.EXCHANGE + "'");
    }

    // ---- Yardımcılar ----------------------------------------------------------------------------

    private interface ChannelAction {
        void run(Channel channel) throws Exception;
    }

    /**
     * İşlemden sonra eşzamanlı bir istek (basic.qos) gönderilir: yayın gibi yanıtsız işlemlerde de sunucunun
     * kararı kanalda sırayla gelir. İzin varsa kanal açık kalır ve test düşer.
     */
    private static void assertAccessRefused(Connection connection, ChannelAction action) throws Exception {
        Channel channel = connection.createChannel();
        try {
            action.run(channel);
            channel.basicQos(0);
        } catch (java.io.IOException | ShutdownSignalException expected) {
            // kanal kapandı; neden aşağıda doğrulanır
        }
        ShutdownSignalException close = channel.getCloseReason();
        assertNotNull(close, "kanal ACCESS_REFUSED ile kapanmalıydı, işlem kabul edildi");
        assertFalse(close.isHardError(), "bağlantı değil kanal kapanmalı");
        AMQP.Channel.Close reason = (AMQP.Channel.Close) close.getReason();
        assertEquals(403, reason.getReplyCode(), reason.getReplyText());
        assertTrue(reason.getReplyText().startsWith("ACCESS_REFUSED"), reason.getReplyText());
        assertTrue(connection.isOpen());
    }

    /**
     * Yönetim API'si yetkiyi iki yerde reddeder: mesaj okumada kendisi (HTTP 401, ACCESS_REFUSED), yayında ise
     * işlemi panel kullanıcısı adına AMQP kanalında dener; RabbitMQ kanalı 403 ACCESS_REFUSED ile kapatır ve
     * API bunu HTTP 400 gövdesinde iletir. İkisinde de gerekçe RabbitMQ'nun izin kontrolüdür.
     */
    private static void assertRefusedHttp(HttpResponse<String> response, int status, String refusal) {
        String detail = "HTTP " + response.statusCode() + " " + response.body();
        assertEquals(status, response.statusCode(), detail);
        assertTrue(response.body().contains("ACCESS_REFUSED - " + refusal + " in vhost '/' refused for user '" + PANEL_USER + "'"),
                detail);
    }

    /**
     * Zamanlanmış outbox turu aynı anda çalışıyorsa publishPending hemen döner; bu yüzden satırın
     * yayınlandı işaretini bekler. Yetki hatasında satır yayınlanmamış kalır ve son hata yazılır.
     */
    private void awaitPublished(UUID id) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            relay.publishPending();
            var row = outbox.findById(id).orElseThrow();
            if (row.getPublishedAt() != null) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("outbox satırı yayınlanmadı: " + outbox.findById(id).orElseThrow().getLastError());
    }

    private void awaitDeadLetterCount(long expected) throws InterruptedException {
        long count = -1;
        for (int i = 0; i < 50 && count != expected; i++) {
            count = deadLetters.count();
            if (count != expected) {
                Thread.sleep(100);
            }
        }
        assertEquals(expected, count, "ödeme DLQ'sundaki mesaj sayısı");
    }

    private static GetResponse await(Connection connection, String queue) throws Exception {
        try (Channel channel = connection.createChannel()) {
            for (int i = 0; i < 50; i++) {
                GetResponse got = channel.basicGet(queue, true);
                if (got != null) {
                    return got;
                }
                Thread.sleep(100);
            }
        }
        throw new AssertionError(queue + " kuyruğunda mesaj yok");
    }

    private static Message message(String id) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(id);
        return new Message("{}".getBytes(StandardCharsets.UTF_8), properties);
    }

    private static HttpResponse<String> panel(String method, String path, String body) throws Exception {
        String auth = Base64.getEncoder().encodeToString((PANEL_USER + ":" + PANEL_PASSWORD).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(RABBIT.getHttpUrl() + path))
                .header("Authorization", "Basic " + auth)
                .header("content-type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        // HTTP/2 yükseltme denemesini (h2c) yönetim eklentisi gövdeli isteklerde bağlantıyı kapatarak karşılıyor.
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static Connection connect(String user, String password) throws Exception {
        return RabbitTestBroker.connect(RABBIT, user, password);
    }
}
