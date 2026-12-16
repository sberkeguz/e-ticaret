package com.sarikaya.e_ticaret.messaging;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.MountableFile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA (P11): yorum yapay zekâsı kurulumu ödemeyi durdurabilir mi?
 *
 * init-review-ai-user.sh başlığı: "Ödeme ve kargo topolojisinden ayrıdır: yorum nesneleri eksik olsa da ödeme
 * etkilenmez." README: "yorum nesneleri eksik olsa da ödeme 'kapalı' görünmez." Ama init-app-users.sh
 * backend.review-ai-events'i "reviews" exchange'ine bağlıyor (reviews yoksa 404 ve betik durur) ve compose'da
 * rabbitmq-init-apps, rabbitmq-init-review-ai'nin BAŞARIYLA bitmesini bekliyor. Yorum kurulumu herhangi bir
 * nedenle düşerse (review_ai şifresinde izinsiz karakter, ad çakışması, reviews* nesnelerinde 406) ödeme
 * kullanıcıları/topolojisi kurulmaz; backend, iyzico-service ve frontend hiç başlamaz.
 *
 * Bu test, yorum topolojisi yokken ödeme kurulumunun çalışmasını bekler (kırmızı). Mimar bağımlılığı bilerek
 * tutarsa bu test ters çevrilmeli ve betik/README'deki iddia düzeltilmelidir.
 */
class ReviewAiInitIsolationQaIntegrationTest {
    private static final String ADMIN_USER = "rabbitmq";
    private static final String ADMIN_PASSWORD = "Adm1nIsolationValue";
    private static final String RABBIT_ALIAS = "rabbitmq";
    private static final Network NETWORK = Network.newNetwork();

    @SuppressWarnings("resource")
    private static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management-alpine")
            .withAdminUser(ADMIN_USER)
            .withAdminPassword(ADMIN_PASSWORD)
            .withNetwork(NETWORK)
            .withNetworkAliases(RABBIT_ALIAS);

    static {
        RABBIT.start();
    }

    @Test
    void ACIK_yorumTopolojisiKurulamasaDa_odemeKurulumuTamamlanir() {
        Map<String, String> env = new HashMap<>(Map.of(
                "RABBITMQ_API", "http://" + RABBIT_ALIAS + ":15672/api",
                "RABBITMQ_ADMIN_USER", ADMIN_USER,
                "RABBITMQ_ADMIN_PASSWORD", ADMIN_PASSWORD,
                "CARGO_USER", "cargo",
                "CARGO_PASSWORD", "CargoIsolationValue",
                "BACKEND_USER", "backend",
                "BACKEND_PASSWORD", "BackendIsolationValue",
                "IYZICO_USER", "iyzico",
                "IYZICO_PASSWORD", "IyzicoIsolationValue"));
        env.put("PANEL_USER", "panel");
        env.put("PANEL_PASSWORD", "PanelIsolationValue");
        env.put("REVIEW_AI_USER", "review_ai");
        // Yorum kurulumu bu şifre yüzünden (izinsiz karakter) düşer; compose'da bu, init-apps'in hiç başlamaması demek.
        env.put("REVIEW_AI_PASSWORD", "yanlis:sifre");

        try (GenericContainer<?> init = new GenericContainer<>("curlimages/curl:8.17.0")) {
            init.withNetwork(NETWORK)
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-cargo-user.sh")),
                            "/init/init-cargo-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-review-ai-user.sh")),
                            "/init/init-review-ai-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-app-users.sh")),
                            "/init/init-app-users.sh")
                    // Yorum betiği düşse de (compose bunu yapmaz, en iyi durum) ödeme betiği çalıştırılır.
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/sh", "-c",
                            "sh /init/init-cargo-user.sh; echo \"CARGO_EXIT=$?\"; sh /init/init-review-ai-user.sh;"
                                    + " echo \"REVIEW_EXIT=$?\"; sh /init/init-app-users.sh; echo \"APPS_EXIT=$?\""))
                    .withEnv(env)
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(3)));
            init.start();
            String logs = init.getLogs();
            assertTrue(logs.contains("CARGO_EXIT=0"), logs);
            assertTrue(logs.contains("REVIEW_EXIT=1"), "ön koşul: yorum kurulumu düşmeli\n" + logs);
            assertEquals(true, logs.contains("APPS_EXIT=0"),
                    "yorum kurulumu düşünce ödeme kurulumu (backend/iyzico kullanıcıları, payments topolojisi) da düştü:\n" + logs);
        }
    }

    /**
     * compose'da iki betik sırasızdır. Ödeme betiği "reviews" yokken backend'in reviews konu iznini atlar; yorum
     * betiği sonra çalışınca kaydı kendisi yazmalı. Yoksa backend reviews'a her anahtarla (review.summary.* dahil)
     * yayın yapabilirdi.
     */
    @Test
    void onceOdemeSonraYorumKurulumu_backendReviewsKonuIzniYazilir() throws Exception {
        Map<String, String> env = new HashMap<>(Map.of(
                "RABBITMQ_API", "http://" + RABBIT_ALIAS + ":15672/api",
                "RABBITMQ_ADMIN_USER", ADMIN_USER,
                "RABBITMQ_ADMIN_PASSWORD", ADMIN_PASSWORD,
                "CARGO_USER", "cargo",
                "CARGO_PASSWORD", "CargoIsolationValue",
                "BACKEND_USER", "backend",
                "BACKEND_PASSWORD", "BackendIsolationValue",
                "IYZICO_USER", "iyzico",
                "IYZICO_PASSWORD", "IyzicoIsolationValue"));
        env.put("PANEL_USER", "panel");
        env.put("PANEL_PASSWORD", "PanelIsolationValue");
        env.put("REVIEW_AI_USER", "review_ai");
        env.put("REVIEW_AI_PASSWORD", "ReviewAiIsolationValue");

        try (GenericContainer<?> init = new GenericContainer<>("curlimages/curl:8.17.0")) {
            init.withNetwork(NETWORK)
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-cargo-user.sh")),
                            "/init/init-cargo-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-review-ai-user.sh")),
                            "/init/init-review-ai-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-app-users.sh")),
                            "/init/init-app-users.sh")
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/sh", "-c",
                            "sh /init/init-cargo-user.sh && sh /init/init-app-users.sh && sh /init/init-review-ai-user.sh;"
                                    + " echo \"ALL_EXIT=$?\""))
                    .withEnv(env)
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(3)));
            init.start();
            String logs = init.getLogs();
            assertTrue(logs.contains("ALL_EXIT=0"), logs);
        }

        HttpRequest get = HttpRequest.newBuilder(URI.create(RABBIT.getHttpUrl() + "/api/users/backend/topic-permissions"))
                .header("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString((ADMIN_USER + ":" + ADMIN_PASSWORD).getBytes(StandardCharsets.UTF_8)))
                .GET().build();
        String body;
        try (HttpClient client = HttpClient.newHttpClient()) {
            body = client.send(get, HttpResponse.BodyHandlers.ofString()).body();
        }
        assertTrue(body.contains("\"exchange\":\"reviews\",\"write\":\"^commands\\\\.(review-summary\\\\.generate|review-analysis\\\\.analyze|review-topics\\\\.discover|review-ai\\\\.power|product-type\\\\.classify|question\\\\.check)$\",\"read\":\"^$\""),
                body);
    }
}
