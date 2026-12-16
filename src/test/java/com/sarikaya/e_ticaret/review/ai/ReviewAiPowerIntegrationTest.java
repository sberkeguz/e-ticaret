package com.sarikaya.e_ticaret.review.ai;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.sarikaya.e_ticaret.messaging.RabbitTestBroker;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Aç/kapat düğmesi uçtan uca: gerçek RabbitMQ, gerçek kurulum betikleri ve kullanıcılar. Servisin yerine test,
 * review_ai kullanıcısıyla komutu okur ve durum bildirir.
 */
@SpringBootTest(properties = {
        "spring.rabbitmq.listener.simple.auto-startup=true",
        "iyzico-service.url=http://127.0.0.1:1",
        "rabbitmq.monitor.password=",
        // Yalnız test için ("test-only-jwt-secret-not-for-production!!").
        "jwt.secret=dGVzdC1vbmx5LWp3dC1zZWNyZXQtbm90LWZvci1wcm9kdWN0aW9uISE=",
        "review-ai.power-button=true",
        "review-ai.analysis.enabled=true",
        "review-ai.analysis.interval-ms=100",
        "review-ai.analysis.initial-delay-ms=1",
})
@AutoConfigureMockMvc
class ReviewAiPowerIntegrationTest {
    private static final Network NETWORK = Network.newNetwork();
    private static final RabbitMQContainer RABBIT = RabbitTestBroker.container(NETWORK);
    private static final String URL = "/api/admin/review-ai/power";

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
    static void rabbit(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        registry.add("spring.rabbitmq.username", () -> RabbitTestBroker.BACKEND_USER);
        registry.add("spring.rabbitmq.password", () -> RabbitTestBroker.BACKEND_PASSWORD);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private ReviewAiPower power;

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void serviceIsAlwaysOnAndTheButtonOnlyTogglesTheSummaryWriter() throws Exception {
        ReviewTestData data = new ReviewTestData(jdbc);
        ReviewApiClient api = new ReviewApiClient(mvc, users);
        long admin = data.user("Yönetici", "Kişi", "ADMIN");
        long customer = data.user("Ali", "Veli");
        long review = data.review(data.product(), customer, 5, "Çok memnun kaldım, teşekkürler.", "PUBLISHED");

        // Yetki: yalnız yönetici görür ve basar.
        assertEquals(403, api.get(URL, customer).status());
        assertEquals(403, api.post(URL, "{\"on\":true}", customer).status());
        assertTrue(List.of(401, 403).contains(api.post(URL, "{\"on\":true}", null).status()));
        assertEquals(400, api.post(URL, "{}", admin).status());

        try (Connection connection = RabbitTestBroker.connect(RABBIT, RabbitTestBroker.REVIEW_AI_USER,
                RabbitTestBroker.REVIEW_AI_PASSWORD); Channel service = connection.createChannel()) {
            // Sahip 2026-12-16: servis hep açık istenir; özet düğmesi kapalı başlar. Servis hazır değilken istek gitmez.
            assertEquals(Boolean.TRUE, nextWish(service));
            report(service, "STARTING");
            waitFor(() -> power.state() == ReviewAiPower.State.STARTING);
            JsonNode starting = api.expect(api.get(URL, admin), 200);
            assertEquals("STARTING", starting.get("state").asString());
            assertFalse(starting.get("summaryOn").asBoolean());
            assertEquals(1, starting.get("pendingReviews").asInt());
            Thread.sleep(500); // birkaç tur geçer
            assertNull(service.basicGet("review-ai.analysis-requests", true));

            // Servis hazır olunca yorum, özet düğmesi kapalıyken de bir kez analize gider.
            report(service, "ON");
            GetResponse[] request = new GetResponse[1];
            waitFor(() -> (request[0] = reviewCommand(service)) != null);
            assertEquals(review, json.readTree(request[0].getBody()).get("data").get("reviewId").asLong());
            Thread.sleep(500);
            assertNull(reviewCommand(service), "bekleyen yorum bir kez gönderilir");
            assertEquals("ON", api.expect(api.get(URL, admin), 200).get("state").asString());

            // Özet düğmesi açılıp kapanır; servis yine hep "açık" istenir ve analiz sürer.
            JsonNode on = api.expect(api.post(URL, "{\"on\":true}", admin), 200);
            assertEquals("ON", on.get("state").asString());
            assertTrue(on.get("summaryOn").asBoolean());
            api.expect(api.post(URL, "{\"on\":true}", admin), 200); // aynı istek yeni denetim kaydı açmaz
            JsonNode off = api.expect(api.post(URL, "{\"on\":false}", admin), 200);
            assertEquals("ON", off.get("state").asString());
            assertFalse(off.get("summaryOn").asBoolean());
            assertEquals(Boolean.TRUE, nextWish(service));
            long second = data.review(data.product(), customer, 4, "Özet kapalıyken yazılan ikinci yorum.", "PUBLISHED");
            waitFor(() -> (request[0] = reviewCommand(service)) != null);
            assertEquals(second, json.readTree(request[0].getBody()).get("data").get("reviewId").asLong());
        }
        assertEquals(List.of("REVIEW_AI_SUMMARY_ON", "REVIEW_AI_SUMMARY_OFF"), jdbc.queryForList(
                "SELECT action FROM admin_audit_log WHERE target_type = 'REVIEW_AI' ORDER BY id", String.class));
    }

    private Boolean nextWish(Channel service) throws Exception {
        Boolean[] wish = new Boolean[1];
        waitFor(() -> (wish[0] = wish(service)) != null);
        return wish[0];
    }

    private Boolean wish(Channel service) {
        GetResponse message = get(service, "review-ai.power-requests");
        if (message == null) {
            return null;
        }
        JsonNode body = json.readTree(message.getBody());
        assertEquals("ReviewAiPowerRequested", body.get("type").asString());
        assertEquals(1, body.get("version").asInt());
        return body.get("data").get("on").asBoolean();
    }

    /** Analiz kuyruğundaki ilk yorum komutu; aynı kuyruğa gelen ürün türü ve soru denetimi komutlarını atlar. */
    private static GetResponse reviewCommand(Channel channel) {
        GetResponse response;
        while ((response = get(channel, "review-ai.analysis-requests")) != null) {
            String key = response.getEnvelope().getRoutingKey();
            if (!ReviewAiTopology.PRODUCT_TYPE_REQUEST_ROUTING_KEY.equals(key)
                    && !ReviewAiTopology.QUESTION_CHECK_ROUTING_KEY.equals(key)) {
                return response;
            }
        }
        return null;
    }

    private static GetResponse get(Channel channel, String queue) {
        try {
            return channel.basicGet(queue, true);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void report(Channel service, String state) throws Exception {
        service.basicPublish("reviews", "review.status.reported", new AMQP.BasicProperties(),
                ("{\"messageId\":\"x\",\"type\":\"ReviewAiStatusReported\",\"version\":1,\"data\":{\"state\":\"" + state
                        + "\",\"detail\":null}}").getBytes(StandardCharsets.UTF_8));
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("15 sn içinde olmadı");
    }
}
