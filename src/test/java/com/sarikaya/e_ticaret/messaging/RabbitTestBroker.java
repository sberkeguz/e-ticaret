package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Testler için compose'daki gibi kurulmuş RabbitMQ: yönetim eklentili imaj, sabit yönetici kullanıcı ve
 * docker/rabbitmq/*.sh kurulum betikleri (topolojinin sahibi). Betikler curl kapsayıcısında gerçek
 * dosyalarla çalışır: init-cargo-user.sh, init-review-ai-user.sh, sonra init-app-users.sh (o, cargo exchange'ine
 * bağ kurar; yorum betiği diğerlerinden bağımsızdır, compose'da sırasızdır). Backend hiçbir şey tanımlamadığı için betikler çalışmadan
 * exchange ve kuyruk yoktur.
 *
 * Şifreler yalnızca bu geçici test kapsayıcıları içindir.
 */
public final class RabbitTestBroker {
    public static final String ADMIN_USER = "rabbitmq";
    public static final String ADMIN_PASSWORD = "rabbitmq_admin_test_password";
    public static final String BACKEND_USER = "backend";
    public static final String BACKEND_PASSWORD = "backend_rabbit_test_password";
    public static final String IYZICO_USER = "iyzico";
    public static final String IYZICO_PASSWORD = "iyzico_rabbit_test_password";
    public static final String CARGO_USER = "cargo";
    public static final String CARGO_PASSWORD = "cargo_rabbit_test_password";
    public static final String PANEL_USER = "panel";
    public static final String PANEL_PASSWORD = "panel_rabbit_test_password";
    public static final String REVIEW_AI_USER = "review_ai";
    public static final String REVIEW_AI_PASSWORD = "review_ai_rabbit_test_password";
    public static final String RABBIT_ALIAS = "rabbitmq";
    /** init-app-users.sh'nin son satırı (başarılı bitiş). */
    public static final String APP_USERS_DONE = "rabbitmq-init-apps: uygulama kullanicilari ve izinleri hazir";
    /** init-review-ai-user.sh'nin son satırı (başarılı bitiş). */
    public static final String REVIEW_AI_DONE = "rabbitmq-init-review-ai: yorum yapay zeka kullanicisi, topolojisi ve izinleri hazir";

    private RabbitTestBroker() {
    }

    /** Başlatılmamış RabbitMQ; betikler onu ağ içindeki "rabbitmq" adıyla bulur. */
    @SuppressWarnings("resource") // Testcontainers (Ryuk) JVM sonunda kapatır.
    public static RabbitMQContainer container(Network network) {
        return new RabbitMQContainer("rabbitmq:4-management-alpine")
                .withAdminUser(ADMIN_USER)
                .withAdminPassword(ADMIN_PASSWORD)
                .withNetwork(network)
                .withNetworkAliases(RABBIT_ALIAS);
    }

    /**
     * Compose'daki sırayla: cargo, yorum yapay zekâsı, sonra uygulama kullanıcıları; yorum ve uygulama betikleri
     * iki kez çalışır (tekrar çalıştırılabilir olmalı). Çıkış kodu 0 yetmez (eksik/boş betik de 0 döner): iki
     * çalıştırmanın da son satırına ulaşıldığı görülmelidir.
     */
    public static void runInitScripts(Network network) {
        try (GenericContainer<?> init = new GenericContainer<>("curlimages/curl:8.17.0")) {
            init.withNetwork(network)
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-cargo-user.sh")),
                            "/init/init-cargo-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-review-ai-user.sh")),
                            "/init/init-review-ai-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-app-users.sh")),
                            "/init/init-app-users.sh")
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/sh", "-c",
                            "sh /init/init-cargo-user.sh && sh /init/init-review-ai-user.sh && sh /init/init-app-users.sh"
                                    + " && sh /init/init-review-ai-user.sh && sh /init/init-app-users.sh"))
                    .withEnv(Map.of(
                            "RABBITMQ_API", "http://" + RABBIT_ALIAS + ":15672/api",
                            "RABBITMQ_ADMIN_USER", ADMIN_USER,
                            "RABBITMQ_ADMIN_PASSWORD", ADMIN_PASSWORD,
                            "CARGO_USER", CARGO_USER,
                            "CARGO_PASSWORD", CARGO_PASSWORD,
                            "BACKEND_USER", BACKEND_USER,
                            "BACKEND_PASSWORD", BACKEND_PASSWORD,
                            "IYZICO_USER", IYZICO_USER,
                            "IYZICO_PASSWORD", IYZICO_PASSWORD))
                    .withEnv("PANEL_USER", PANEL_USER)
                    .withEnv("PANEL_PASSWORD", PANEL_PASSWORD)
                    .withEnv("REVIEW_AI_USER", REVIEW_AI_USER)
                    .withEnv("REVIEW_AI_PASSWORD", REVIEW_AI_PASSWORD)
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(3)));
            try {
                init.start();
            } catch (RuntimeException failed) {
                throw new IllegalStateException("RabbitMQ kurulum betikleri başarısız: " + init.getLogs(), failed);
            }
            Long exitCode = init.getCurrentContainerInfo().getState().getExitCodeLong();
            String logs = init.getLogs();
            if (exitCode == null || exitCode != 0 || logs.split(APP_USERS_DONE, -1).length - 1 != 2
                    || logs.split(REVIEW_AI_DONE, -1).length - 1 != 2) {
                throw new IllegalStateException("RabbitMQ kurulum betikleri başarısız (çıkış " + exitCode + "): " + logs);
            }
        }
    }

    public static Connection connect(RabbitMQContainer rabbit, String user, String password) throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(rabbit.getHost());
        factory.setPort(rabbit.getAmqpPort());
        factory.setUsername(user);
        factory.setPassword(password);
        return factory.newConnection();
    }
}
