package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.shipment.messaging.CargoTopology;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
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
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: docker/rabbitmq/init-app-users.sh'nin kendisi (tekrar çalıştırma, var olan topoloji, şifre değişimi,
 * korumalar, sırların loga düşmemesi). Kendi geçici RabbitMQ'sunu açar.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InitAppUsersScriptQaIntegrationTest {
    private static final String ADMIN_USER = "rabbitmq";
    private static final String ADMIN_PASSWORD = "Adm1nSecretValue";
    private static final String RABBIT_ALIAS = "rabbitmq";
    private static final String DONE = "rabbitmq-init-apps: uygulama kullanicilari ve izinleri hazir";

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

    private record Run(long exitCode, String logs) {
    }

    private static Map<String, String> env(String backendPassword) {
        Map<String, String> env = new HashMap<>(Map.of(
                "RABBITMQ_API", "http://" + RABBIT_ALIAS + ":15672/api",
                "RABBITMQ_ADMIN_USER", ADMIN_USER,
                "RABBITMQ_ADMIN_PASSWORD", ADMIN_PASSWORD,
                "CARGO_USER", "cargo",
                "CARGO_PASSWORD", "CargoSecretValue",
                "BACKEND_USER", "backend",
                "BACKEND_PASSWORD", backendPassword,
                "IYZICO_USER", "iyzico",
                "IYZICO_PASSWORD", "IyzicoSecretValue"));
        env.put("PANEL_USER", "panel");
        env.put("PANEL_PASSWORD", "PanelSecretValue");
        return env;
    }

    private static Run run(String command, Map<String, String> env) {
        try (GenericContainer<?> init = new GenericContainer<>("curlimages/curl:8.17.0")) {
            init.withNetwork(NETWORK)
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-cargo-user.sh")),
                            "/init/init-cargo-user.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "rabbitmq", "init-app-users.sh")),
                            "/init/init-app-users.sh")
                    // Konteyner hep 0 ile biter; betiğin gerçek çıkış kodu son satırda.
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/sh", "-c",
                            "(" + command + "); echo \"QA_EXIT=$?\""))
                    .withEnv(env)
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(3)));
            init.start();
            String logs = init.getLogs();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("QA_EXIT=(\\d+)").matcher(logs);
            long code = m.find() ? Long.parseLong(m.group(1)) : -1;
            return new Run(code, logs);
        }
    }

    /** Eski kodun (a9da521) kurduğu kuyruklar; bekleme kuyrukları (TTL) mesajsız bırakılır, yoksa sayılar kendiliğinden değişir. */
    private static final String[] QUEUES_WITH_MESSAGES = {PaymentEventTopology.QUEUE, PaymentEventTopology.DEAD_LETTER_QUEUE,
            PaymentEventTopology.CHARGE_QUEUE, PaymentEventTopology.UNROUTED_QUEUE, CargoTopology.EVENTS_QUEUE,
            CargoTopology.EVENTS_DEAD_LETTER_QUEUE, CargoTopology.UNROUTED_QUEUE, CargoTopology.SHIPMENT_REQUESTS_QUEUE,
            CargoTopology.SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE};
    private static final String[] RETRY_QUEUES = {PaymentEventTopology.retryQueue(1), PaymentEventTopology.retryQueue(2),
            PaymentEventTopology.retryQueue(3), CargoTopology.EVENTS_ROUTE.retryQueue(1), CargoTopology.EVENTS_ROUTE.retryQueue(2),
            CargoTopology.EVENTS_ROUTE.retryQueue(3)};

    /**
     * Göç senaryosu: canlı broker'da topolojiyi eski kod (backend yöneticiyken, TopologyDeclarables'taki birebir
     * kopya; iyzico-service ve cargo-service de aynı tanımlarla) kurmuş, kuyruklarda mesaj bekliyor. Betikler sonradan
     * iki kez çalışır: 406 (PRECONDITION_FAILED) yok, çıkış 0, hiçbir kuyruğun mesaj sayısı değişmez.
     */
    @Test
    @Order(1)
    void varOlanTopolojiyleCalisir_406Yok_ikiKezAyniSonuc() throws Exception {
        CachingConnectionFactory factory = new CachingConnectionFactory(RABBIT.getHost(), RABBIT.getAmqpPort());
        factory.setUsername(ADMIN_USER);
        factory.setPassword(ADMIN_PASSWORD);
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(CachingConnectionFactory.class, () -> factory);
            ctx.register(TopologyDeclarables.class);
            ctx.registerBean(RabbitAdmin.class, () -> new RabbitAdmin(factory));
            ctx.refresh();
            ctx.getBean(RabbitAdmin.class).initialize();
        } finally {
            factory.destroy();
        }
        Map<String, Integer> before = new LinkedHashMap<>();
        // iyzico-service (amqplib) tanımı: assertExchange(..., {durable, alternateExchange}) = aynı argüman tablosu.
        try (Connection c = connect(ADMIN_USER, ADMIN_PASSWORD); var ch = c.createChannel()) {
            ch.exchangeDeclare(PaymentEventTopology.UNROUTED_EXCHANGE, "fanout", true, false, false, Map.of());
            ch.exchangeDeclare(PaymentEventTopology.EXCHANGE, "topic", true, false, false,
                    Map.of("alternate-exchange", PaymentEventTopology.UNROUTED_EXCHANGE));
            ch.confirmSelect();
            for (String queue : QUEUES_WITH_MESSAGES) {
                ch.basicPublish("", queue, null, "{}".getBytes(StandardCharsets.UTF_8));
            }
            ch.waitForConfirmsOrDie(5_000);
            for (String queue : QUEUES_WITH_MESSAGES) {
                before.put(queue, ch.queueDeclarePassive(queue).getMessageCount());
            }
            for (String queue : RETRY_QUEUES) {
                before.put(queue, ch.queueDeclarePassive(queue).getMessageCount());
            }
        }
        for (String queue : QUEUES_WITH_MESSAGES) {
            assertEquals(1, before.get(queue), queue);
        }

        Run r = run("sh /init/init-cargo-user.sh && sh /init/init-app-users.sh"
                        + " && sh /init/init-cargo-user.sh && sh /init/init-app-users.sh",
                env("BackendSecretOne"));
        assertEquals(0, r.exitCode(), r.logs());
        assertEquals(2, r.logs().split(DONE, -1).length - 1, r.logs());
        assertFalse(r.logs().contains("406") || r.logs().contains("PRECONDITION_FAILED"), r.logs());

        Map<String, Integer> after = new LinkedHashMap<>();
        try (Connection c = connect(ADMIN_USER, ADMIN_PASSWORD); var ch = c.createChannel()) {
            for (String queue : before.keySet()) {
                after.put(queue, ch.queueDeclarePassive(queue).getMessageCount());
            }
        }
        assertEquals(before, after, "betikler hiçbir kuyruğun mesajına dokunmamalı");
        try (Connection backend = connect("backend", "BackendSecretOne")) {
            assertTrue(backend.isOpen());
        }
    }

    @Test
    @Order(2)
    void sifreDegisinceYeniSifreGecer_eskiReddedilir() throws Exception {
        Run r = run("sh /init/init-app-users.sh", env("BackendSecretTwo"));
        assertEquals(0, r.exitCode(), r.logs());
        try (Connection backend = connect("backend", "BackendSecretTwo")) {
            assertTrue(backend.isOpen());
        }
        assertThrows(Exception.class, () -> connect("backend", "BackendSecretOne").close());
    }

    /** Hiçbir şifre (başarıda ya da hatada) konteyner loguna yazılmamalı. */
    @Test
    @Order(3)
    void basariliCalismaLogundaSifreYok() {
        Map<String, String> env = env("BackendSecretTwo");
        Run r = run("sh /init/init-app-users.sh", env);
        assertEquals(0, r.exitCode(), r.logs());
        for (String key : new String[]{"RABBITMQ_ADMIN_PASSWORD", "BACKEND_PASSWORD", "IYZICO_PASSWORD", "PANEL_PASSWORD"}) {
            assertFalse(r.logs().contains(env.get(key)), key + " loga yazıldı");
        }
    }

    /** JSON'u bozan bir şifre (satır sonu / sekme) PUT /users'ı 400 ile düşürür; RabbitMQ'nun yanıtı loga yazılır. */
    @Test
    @Order(4)
    void hataliSifreHataLogundaSifreYok() {
        String bad = "Leak\tMe\nSecretTail";
        Run r = run("sh /init/init-app-users.sh", env(bad));
        assertNotEquals(0, r.exitCode(), "kaçırılmayan kontrol karakteri ile betik başarısız olmalı: " + r.logs());
        assertFalse(r.logs().contains("SecretTail") || r.logs().contains("Leak"), "şifre parçası loga yazıldı:\n" + r.logs());
    }

    /** Ad çakışma koruması: yönetici adı backend'e verilirse betik durmalı, yönetici etiketi kalmalı. */
    @Test
    @Order(5)
    void korumaYoneticiAdiniReddeder() throws Exception {
        Map<String, String> env = env("BackendSecretTwo");
        env.put("BACKEND_USER", ADMIN_USER);
        Run r = run("sh /init/init-app-users.sh", env);
        assertNotEquals(0, r.exitCode(), r.logs());
        assertTrue(tagsOf(ADMIN_USER, ADMIN_PASSWORD).contains("administrator"));
    }

    /**
     * Koruma çiftleri "a|b" dizgesinden ayrıştırıyor: adın içinde "|" varsa ayrıştırma bozulur ve aynı ad iki
     * kez verilse de koruma geçer; PUT /users yöneticinin administrator etiketini siler.
     */
    @Test
    @Order(6)
    void korumaAdindaDikeyCizgiOlsaDaCalisir() throws Exception {
        String pipeAdmin = "ops|admin";
        String pipePassword = "PipeAdminSecret";
        assertEquals(204 / 100, http("PUT", "/api/users/ops%7Cadmin",
                "{\"password\":\"" + pipePassword + "\",\"tags\":\"administrator\"}").statusCode() / 100);
        assertEquals(2, http("PUT", "/api/permissions/%2F/ops%7Cadmin",
                "{\"configure\":\".*\",\"write\":\".*\",\"read\":\".*\"}").statusCode() / 100);
        Map<String, String> env = env("BackendSecretTwo");
        env.put("RABBITMQ_ADMIN_USER", pipeAdmin);
        env.put("RABBITMQ_ADMIN_PASSWORD", pipePassword);
        env.put("PANEL_USER", pipeAdmin);
        Run r = run("sh /init/init-app-users.sh", env);
        String tags = tagsOf(pipeAdmin, pipePassword);
        assertNotEquals(0, r.exitCode(), "koruma geçildi, betik başarıyla bitti; yönetici etiketleri şimdi: " + tags + "\n" + r.logs());
        assertTrue(tags.contains("administrator"), tags);
    }

    /** README'deki şifre değişimi: şifre komut satırına değil stdin'e verilir; yeni şifreyle giriş çalışır. */
    @Test
    @Order(7)
    void sifreStdinIleDegisir_yeniSifreyleGirisCalisir() throws Exception {
        String newPassword = "BackendSecretThree";
        var result = RABBIT.execInContainer("sh", "-c",
                "printf '%s' \"$1\" | rabbitmqctl change_password backend", "sh", newPassword);
        assertEquals(0, result.getExitCode(), result.getStderr());
        try (Connection backend = connect("backend", newPassword)) {
            assertTrue(backend.isOpen());
        }
        assertThrows(Exception.class, () -> connect("backend", "BackendSecretTwo").close());
    }

    private static String tagsOf(String user, String password) throws Exception {
        HttpResponse<String> me = http(user, password, "GET", "/api/whoami", null);
        return me.statusCode() + " " + me.body();
    }

    private static HttpResponse<String> http(String method, String path, String body) throws Exception {
        return http(ADMIN_USER, ADMIN_PASSWORD, method, path, body);
    }

    private static HttpResponse<String> http(String user, String password, String method, String path, String body) throws Exception {
        String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(RABBIT.getHttpUrl() + path))
                .header("Authorization", "Basic " + auth)
                .header("content-type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static Connection connect(String user, String password) throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getAmqpPort());
        factory.setUsername(user);
        factory.setPassword(password);
        return factory.newConnection();
    }
}
