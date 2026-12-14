package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.MessageProperties;
import com.sarikaya.e_ticaret.review.ai.ReviewAiTopology;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Yorum yapay zekâsı kuyrukları disk alarmına (ödemeyi de durdurur) yol açacak kadar büyüyemez: hepsinde süre, adet
 * ve bayt sınırı vardır. Ödeme ve kargo kuyruklarında böyle bir sınır yoktur (mesaj atılmaz).
 */
class ReviewAiQueueLimitsTest {
    private static final long HOUR = 3_600_000L;
    private static final long MIB = 1024 * 1024;
    private static final String REQUESTS = "review-ai.summary-requests";
    private static final String EVENTS = "backend.review-ai-events";
    private static final Network NETWORK = Network.newNetwork();
    private static final RabbitMQContainer RABBIT = RabbitTestBroker.container(NETWORK);

    @BeforeAll
    static void start() {
        RABBIT.start();
        RabbitTestBroker.runInitScripts(NETWORK);
    }

    @AfterAll
    static void stop() {
        RABBIT.stop();
        NETWORK.close();
    }

    @Test
    void everyReviewQueueIsBounded() throws Exception {
        Map<String, JsonNode> queues = queues();
        limits(queues, REQUESTS, 6 * HOUR, 500, 16 * MIB, "reject-publish");
        limits(queues, REQUESTS + ".dlq", HOUR, 100, 4 * MIB, "drop-head");
        limits(queues, "reviews.unrouted", HOUR, 100, 4 * MIB, "drop-head");
        limits(queues, EVENTS, 6 * HOUR, 1000, 4 * MIB, "drop-head");
        limits(queues, EVENTS + ".dlq", HOUR, 200, 2 * MIB, "drop-head");
        limits(queues, EVENTS + ".retry.1", 5_000, 500, MIB, "drop-head");
        limits(queues, EVENTS + ".retry.2", 30_000, 500, MIB, "drop-head");
        limits(queues, EVENTS + ".retry.3", 120_000, 500, MIB, "drop-head");
        limits(queues, "review-ai.analysis-requests", 6 * HOUR, 5000, 32 * MIB, "reject-publish");
        limits(queues, "review-ai.analysis-requests.dlq", HOUR, 100, 8 * MIB, "drop-head");
        limits(queues, "review-ai.power-requests", 15_000, 1, 65_536, "drop-head");
        limits(queues, "backend.review-ai-status", 30_000, 5, 65_536, "drop-head");

        long bytes = 0;
        int count = 0;
        for (Map.Entry<String, JsonNode> queue : queues.entrySet()) {
            if (isReview(queue.getKey())) {
                count++;
                bytes += queue.getValue().get("x-max-length-bytes").asLong();
            }
        }
        assertEquals(12, count, "sınırı sınanmamış yorum kuyruğu kalmamalı");
        assertEquals(73 * MIB + 2 * 65_536, bytes);
    }

    /** Süresi dolan ya da atılan mesaj son duraktan (DLQ, unrouted) başka yere taşınmaz. */
    @Test
    void lastStopsHaveNoDeadLetterTarget() throws Exception {
        Map<String, JsonNode> queues = queues();
        for (String name : new String[]{REQUESTS + ".dlq", "reviews.unrouted", EVENTS + ".dlq"}) {
            assertFalse(queues.get(name).has("x-dead-letter-exchange"), name);
        }
        assertEquals("reviews.dlx", queues.get(REQUESTS).get("x-dead-letter-exchange").asString());
        assertEquals(EVENTS + ".dlq", queues.get(EVENTS).get("x-dead-letter-routing-key").asString());
        assertEquals(EVENTS, queues.get(EVENTS + ".retry.1").get("x-dead-letter-routing-key").asString());
    }

    @Test
    void paymentAndCargoQueuesAreNotBounded() throws Exception {
        Map<String, JsonNode> queues = queues();
        assertTrue(queues.containsKey("iyzico.charge-requests") && queues.containsKey("cargo.shipment-requests"));
        for (Map.Entry<String, JsonNode> queue : queues.entrySet()) {
            if (!isReview(queue.getKey())) {
                assertFalse(queue.getValue().has("x-max-length"), queue.getKey());
                assertFalse(queue.getValue().has("x-max-length-bytes"), queue.getKey());
                assertFalse(queue.getValue().has("x-overflow"), queue.getKey());
            }
        }
        for (String group : new String[]{"backend.payment-events", "backend.shipment-events"}) {
            assertFalse(queues.get(group + ".dlq").has("x-message-ttl"));
        }
    }

    /** Dolu istek kuyruğu yeni isteği reddeder (onay gelmez, istek işaretlenmez); DLQ ve unrouted dolmaz. */
    @Test
    void fullRequestQueueRejectsThePublisher() throws Exception {
        try (Connection connection = RabbitTestBroker.connect(RABBIT, RabbitTestBroker.BACKEND_USER,
                RabbitTestBroker.BACKEND_PASSWORD); Channel channel = connection.createChannel()) {
            channel.confirmSelect();
            for (int i = 0; i < 500; i++) {
                publish(channel);
            }
            assertTrue(channel.waitForConfirms(10_000), "sınıra kadar kabul edilmeli");
            publish(channel);
            assertFalse(channel.waitForConfirms(10_000), "501. istek reddedilmeli");
        } finally {
            api("DELETE", "/queues/%2F/" + REQUESTS + "/contents", "");
        }
        assertEquals(0, messages(REQUESTS + ".dlq"));
        assertEquals(0, messages("reviews.unrouted"));
    }

    /** Kuyruk önceden farklı ayarla kurulmuşsa yorum betiği hata verip durur ve kuyruğa dokunmaz. */
    @Test
    void existingQueueWithOtherArgumentsStopsTheScriptAndIsKept() throws Exception {
        assertTrue(api("DELETE", "/queues/%2F/reviews.unrouted", "").startsWith("204"));
        assertTrue(api("PUT", "/queues/%2F/reviews.unrouted", "{\"durable\":true,\"arguments\":{}}").startsWith("201"));
        try {
            String logs = runReviewScript();
            assertTrue(logs.contains("EXIT=1"), logs);
            assertTrue(logs.contains("inequivalent arg"), logs);
            assertFalse(queues().get("reviews.unrouted").has("x-message-ttl"));
            System.out.println("P13 farklı ayar: " + logs);
        } finally {
            api("DELETE", "/queues/%2F/reviews.unrouted", "");
            String logs = runReviewScript();
            assertTrue(logs.contains("EXIT=0"), logs);
        }
    }

    private static void publish(Channel channel) throws Exception {
        channel.basicPublish(ReviewAiTopology.EXCHANGE, ReviewAiTopology.SUMMARY_REQUEST_ROUTING_KEY,
                MessageProperties.PERSISTENT_BASIC, new byte[]{'x'});
    }

    private static void limits(Map<String, JsonNode> queues, String name, long ttl, long length, long bytes, String overflow) {
        JsonNode args = queues.get(name);
        assertEquals(ttl, args.path("x-message-ttl").asLong(-1), name + " süre");
        assertEquals(length, args.path("x-max-length").asLong(-1), name + " adet");
        assertEquals(bytes, args.path("x-max-length-bytes").asLong(-1), name + " bayt");
        assertEquals(overflow, args.path("x-overflow").asString("yok"), name + " taşma");
    }

    private static boolean isReview(String name) {
        return name.startsWith("review") || name.startsWith("backend.review-ai-");
    }

    private static Map<String, JsonNode> queues() throws Exception {
        String response = api("GET", "/queues/%2F?columns=name,arguments", "");
        assertTrue(response.startsWith("200"), response);
        Map<String, JsonNode> queues = new TreeMap<>();
        for (JsonNode queue : JsonMapper.builder().build().readTree(response.substring(4))) {
            queues.put(queue.get("name").asString(), queue.get("arguments"));
        }
        return queues;
    }

    private static int messages(String queue) throws Exception {
        try (Connection connection = RabbitTestBroker.connect(RABBIT, RabbitTestBroker.ADMIN_USER,
                RabbitTestBroker.ADMIN_PASSWORD); Channel channel = connection.createChannel()) {
            return channel.queueDeclarePassive(queue).getMessageCount();
        }
    }

    /** Yönetim API'si (yalnız bu testin geçici kapsayıcısı); dönen metin "kod gövde". */
    private static String api(String method, String path, String body) throws Exception {
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(RABBIT.getHttpUrl() + "/api" + path))
                .header("content-type", "application/json")
                .header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(
                        (RabbitTestBroker.ADMIN_USER + ":" + RabbitTestBroker.ADMIN_PASSWORD).getBytes()))
                .method(method, java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
        try (java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1).build()) {
            java.net.http.HttpResponse<String> response = client.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            return response.statusCode() + " " + response.body();
        }
    }

    private static String runReviewScript() {
        try (GenericContainer<?> init = new GenericContainer<>("curlimages/curl:8.17.0")) {
            init.withNetwork(NETWORK)
                    .withCopyFileToContainer(MountableFile.forHostPath(
                            Path.of("docker", "rabbitmq", "init-review-ai-user.sh")), "/init/init-review-ai-user.sh")
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/sh", "-c",
                            "sh /init/init-review-ai-user.sh; echo \"EXIT=$?\""))
                    .withEnv(Map.of(
                            "RABBITMQ_API", "http://" + RabbitTestBroker.RABBIT_ALIAS + ":15672/api",
                            "RABBITMQ_ADMIN_USER", RabbitTestBroker.ADMIN_USER,
                            "RABBITMQ_ADMIN_PASSWORD", RabbitTestBroker.ADMIN_PASSWORD,
                            "CARGO_USER", RabbitTestBroker.CARGO_USER,
                            "BACKEND_USER", RabbitTestBroker.BACKEND_USER,
                            "IYZICO_USER", RabbitTestBroker.IYZICO_USER,
                            "PANEL_USER", RabbitTestBroker.PANEL_USER,
                            "REVIEW_AI_USER", RabbitTestBroker.REVIEW_AI_USER,
                            "REVIEW_AI_PASSWORD", RabbitTestBroker.REVIEW_AI_PASSWORD))
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(3)));
            init.start();
            return init.getLogs();
        }
    }
}
