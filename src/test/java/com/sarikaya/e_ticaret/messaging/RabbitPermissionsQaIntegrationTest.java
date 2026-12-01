package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.ShutdownSignalException;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.shipment.messaging.CargoTopology;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.Network;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.stream.Stream;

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
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.REVIEW_AI_PASSWORD;
import static com.sarikaya.e_ticaret.messaging.RabbitTestBroker.REVIEW_AI_USER;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: dar izinli RabbitMQ kullanıcılarını (init-app-users.sh) kırma denemeleri. Spring bağlamı açmaz.
 * Topolojiyi yalnızca kurulum betikleri kurar (RabbitTestBroker); hiçbir servis kullanıcısının configure izni yoktur.
 *
 * Bölümler:
 *  - ACIK_*: QA'nın bulduğu açıklar (v1'de kırmızıydı); betikler topolojinin sahibi olunca kapandı (kilit testi).
 *  - sertlik_*: saldırı reddedilmeli (kilit testi).
 *  - kabulEdilenRisk_*: planın bilerek bıraktığı yetki; bugünkü davranışı belgeler (yeşil). Yetki daralırsa
 *    bu testler düşer ve belge güncellenir.
 *  - yorum_*: yorum yapay zekâsı topolojisi (init-review-ai-user.sh) ve review_ai / backend izinleri.
 */
class RabbitPermissionsQaIntegrationTest {
    private static final byte[] CARD_COMMAND =
            "{\"type\":\"ChargeRequested\",\"card\":{\"number\":\"5528790000000008\",\"cvc\":\"123\"}}".getBytes(StandardCharsets.UTF_8);

    private static final Network NETWORK = Network.newNetwork();
    private static final RabbitMQContainer RABBIT = RabbitTestBroker.container(NETWORK);

    private static final Connection admin;
    private static final Connection backend;
    private static final Connection iyzico;
    private static final Connection cargo;
    private static final Connection reviewAi;

    // Yorum yapay zekâsı topolojisi (init-review-ai-user.sh + init-app-users.sh). Backend tarafında henüz
    // ReviewAiTopology yok; adlar plan (c) "Python servisi sözleşmesi (v1)" ile aynı.
    private static final String REVIEWS = "reviews";
    private static final String REVIEWS_UNROUTED = "reviews.unrouted";
    private static final String REVIEWS_DLX = "reviews.dlx";
    private static final String SUMMARY_REQUESTS = "review-ai.summary-requests";
    private static final String SUMMARY_REQUESTS_DLQ = "review-ai.summary-requests.dlq";
    private static final String REVIEW_AI_EVENTS = "backend.review-ai-events";
    private static final String SUMMARY_COMMAND_KEY = "commands.review-summary.generate";

    static {
        RABBIT.start();
        runInitScripts();
        try {
            admin = connect(ADMIN_USER, ADMIN_PASSWORD);
            backend = connect(BACKEND_USER, BACKEND_PASSWORD);
            iyzico = connect(IYZICO_USER, IYZICO_PASSWORD);
            cargo = connect(CARGO_USER, CARGO_PASSWORD);
            reviewAi = connect(REVIEW_AI_USER, REVIEW_AI_PASSWORD);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Bir test topolojiyi bozmayı başarırsa (yani düşerse) sonraki testler için betikler her şeyi geri kurar. */
    private static void runInitScripts() {
        RabbitTestBroker.runInitScripts(NETWORK);
    }

    @AfterAll
    static void close() throws Exception {
        for (Connection c : new Connection[]{admin, backend, iyzico, cargo, reviewAi}) {
            if (c != null && c.isOpen()) {
                c.close();
            }
        }
    }

    @BeforeEach
    void cleanState() throws Exception {
        try (Channel ch = admin.createChannel()) {
            for (String q : new String[]{PaymentEventTopology.QUEUE, PaymentEventTopology.DEAD_LETTER_QUEUE,
                    PaymentEventTopology.CHARGE_QUEUE, PaymentEventTopology.UNROUTED_QUEUE,
                    CargoTopology.EVENTS_QUEUE, CargoTopology.UNROUTED_QUEUE, CargoTopology.SHIPMENT_REQUESTS_QUEUE,
                    SUMMARY_REQUESTS, SUMMARY_REQUESTS_DLQ, REVIEW_AI_EVENTS, REVIEW_AI_EVENTS + ".dlq", REVIEWS_UNROUTED}) {
                ch.queuePurge(q);
            }
        }
    }

    // ==== ACIK_*: yeni açıklar (bugün kırmızı) ===================================================

    /**
     * Plan: "backend iyzico.charge-requests'i okuyamaz (kart bilgili komutlar orada)". Ama backend'in konu-okuma
     * izni commands.payment.charge anahtarına da açık ve okuyabildiği/yazabildiği kuyruklar var: kendi kuyruğunu
     * payments'a bu anahtarla bağlayıp her kart komutunun kopyasını alabilir.
     */
    @ParameterizedTest
    @ValueSource(strings = {PaymentEventTopology.QUEUE, CargoTopology.EVENTS_QUEUE,
            CargoTopology.UNROUTED_QUEUE, PaymentEventTopology.UNROUTED_QUEUE})
    void ACIK_backendKendiKuyrugunuKartKomutlarinaBaglayamaz(String queue) throws Exception {
        try {
            assertAccessRefused(backend, ch -> ch.queueBind(queue, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.queueUnbind(queue, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY);
            }
        }
    }

    /**
     * Uçtan uca etkisi (v1 açığı): backend tek bir bağ ekleyince her kart komutu cargo.unrouted kuyruğuna da
     * kopyalanıyor ve cargo kullanıcısı onu okuyabiliyordu. Artık bağ reddedilir, kuyruğa hiçbir şey düşmez ve
     * cargo'nun o kuyruğu okuma izni de yoktur (iki katman ayrı ayrı doğrulanır).
     */
    @Test
    void ACIK_kartKomutuCargoKullanicisinaSizmaz() throws Exception {
        try {
            try (Channel ch = backend.createChannel()) {
                ch.queueBind(CargoTopology.UNROUTED_QUEUE, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY);
            } catch (Exception refused) {
                // reddedildiyse beklenen durum; aşağıdaki doğrulama geçer
            }
            publishConfirmed(admin, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY, CARD_COMMAND);
            Thread.sleep(300);
            // Kart komutu cargo.unrouted'a kopyalanmamalı (yönetici sayar; gövde hiçbir yere yazılmaz).
            assertEquals(0, messageCount(CargoTopology.UNROUTED_QUEUE), "kart komutu cargo.unrouted kuyruğuna sızdı");
            // Sızsaydı bile cargo kullanıcısı o kuyruğu okuyamamalı.
            assertAccessRefused(cargo, ch -> ch.basicGet(CargoTopology.UNROUTED_QUEUE, true));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.queueUnbind(CargoTopology.UNROUTED_QUEUE, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY);
            }
        }
    }

    /**
     * payments.unrouted kuyruğu, yönlenemeyen ödeme komutlarını (kart bilgisiyle) tutar. Backend bu kuyruktan
     * okuyamamalı. v1'de backend iyzico.charge-requests bağını kaldırıp komutu yönlenemez kılabiliyor ve kuyruğu
     * okuyabiliyordu. Önce bağı kaldıramadığı, sonra (yönetici yönlenemeyen bir komut hazırlasa da) okuyamadığı
     * doğrulanır.
     */
    @Test
    void ACIK_backendYonlenemeyenKartKomutlariniOkuyamaz() throws Exception {
        try {
            assertAccessRefused(backend, ch ->
                    ch.queueUnbind(PaymentEventTopology.CHARGE_QUEUE, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY));

            try (Channel ch = admin.createChannel()) {
                ch.queueUnbind(PaymentEventTopology.CHARGE_QUEUE, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY);
            }
            publishConfirmed(admin, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY, CARD_COMMAND);
            awaitMessageCount(PaymentEventTopology.UNROUTED_QUEUE, 1);

            assertAccessRefused(backend, ch -> ch.basicGet(PaymentEventTopology.UNROUTED_QUEUE, true));
            assertEquals(1, messageCount(PaymentEventTopology.UNROUTED_QUEUE), "komut yerinde kalmalı");
        } finally {
            runInitScripts();
        }
    }

    /**
     * Exchange'den exchange'e bağ: backend, payments'ı (hedef, write izni var) cargo.retry'a (kaynak, read izni var;
     * direct olduğu için konu izni denetlenmez) "payment.succeeded" anahtarıyla bağlar. Sonra cargo kullanıcısı
     * cargo.retry'a (direct, konu izni yok) payment.succeeded yayınlar ve backend'in ödeme kuyruğuna SAHTE ödeme
     * olayı düşer. Bağ kalıcıdır: backend bir kez ele geçirilirse cargo kullanıcısı sürekli ödeme olayı uydurabilir.
     */
    @Test
    void ACIK_cargoKullanicisiOdemeOlayiUyduramaz() throws Exception {
        try {
            try (Channel ch = backend.createChannel()) {
                ch.exchangeBind(PaymentEventTopology.EXCHANGE, CargoTopology.SHIPMENT_REQUESTS_RETRY_EXCHANGE, "payment.succeeded");
            } catch (Exception refused) {
                // reddedildiyse beklenen durum
            }
            try (Channel ch = cargo.createChannel()) {
                ch.confirmSelect();
                ch.basicPublish(CargoTopology.SHIPMENT_REQUESTS_RETRY_EXCHANGE, "payment.succeeded", null,
                        "{\"type\":\"PaymentSucceeded\",\"orderId\":1}".getBytes(StandardCharsets.UTF_8));
                ch.waitForConfirmsOrDie(5_000);
            }
            Thread.sleep(300);
            try (Channel ch = admin.createChannel()) {
                GetResponse forged = ch.basicGet(PaymentEventTopology.QUEUE, true);
                assertNull(forged, "cargo kullanıcısının uydurduğu payment.succeeded backend.payment-events kuyruğuna düştü");
            }
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.exchangeUnbind(PaymentEventTopology.EXCHANGE, CargoTopology.SHIPMENT_REQUESTS_RETRY_EXCHANGE, "payment.succeeded");
            }
        }
    }

    /** Aynı yolun tersi: backend payments → cargo bağıyla tüm ödeme olaylarını cargo kullanıcısına okutabilir. */
    @Test
    void ACIK_backendExchangeBagiKuramaz() throws Exception {
        try {
            assertAccessRefused(backend, ch -> ch.exchangeBind(CargoTopology.EXCHANGE, PaymentEventTopology.EXCHANGE, "payment.#"));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.exchangeUnbind(CargoTopology.EXCHANGE, PaymentEventTopology.EXCHANGE, "payment.#");
            }
        }
    }

    // ==== sertlik_*: reddedilmeli (bugün yeşil) =================================================

    @ParameterizedTest
    @ValueSource(strings = {"", "#", "*", "commands.payment.*", "commands.#", "payment.#", "Commands.payment.charge",
            "commands.payment.charge.x", "xcommands.payment.charge", "payment.succeeded\ncommands.payment.charge"})
    void sertlik_backendPaymentsUzerindeKomutDisiAnahtarYayinlayamaz(String routingKey) throws Exception {
        assertAccessRefused(backend, ch -> ch.basicPublish(PaymentEventTopology.EXCHANGE, routingKey, null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "#", "payment.*", "payment.succeeded", "payment.succeeded.x", "commands.payment.charge",
            "PAYMENT.succeeded", "payment."})
    void sertlik_iyzicoOdemeOlayiDisindaAnahtarYayinlayamaz(String routingKey) throws Exception {
        if (routingKey.equals("payment.succeeded")) {
            // izinli anahtar: kontrol amaçlı, kanal açık kalmalı
            try (Channel ch = iyzico.createChannel()) {
                ch.basicPublish(PaymentEventTopology.EXCHANGE, routingKey, null, "{}".getBytes(StandardCharsets.UTF_8));
                ch.basicQos(0);
                assertTrue(ch.isOpen());
            }
            return;
        }
        assertAccessRefused(iyzico, ch -> ch.basicPublish(PaymentEventTopology.EXCHANGE, routingKey, null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"amq.topic", "amq.direct", "amq.fanout", "amq.headers", "amq.match"})
    void sertlik_backendVeIyzicoHazirExchangeleriKullanamaz(String exchange) throws Exception {
        assertAccessRefused(backend, ch -> ch.basicPublish(exchange, "payment.succeeded", null, new byte[0]));
        assertAccessRefused(iyzico, ch -> ch.basicPublish(exchange, "payment.succeeded", null, new byte[0]));
        assertAccessRefused(backend, ch -> ch.queueBind(PaymentEventTopology.QUEUE, exchange, "#"));
    }

    @Test
    void sertlik_iyzicoBackendNesnelerineDokunamaz() throws Exception {
        assertAccessRefused(iyzico, ch -> ch.queueDelete(PaymentEventTopology.QUEUE));
        assertAccessRefused(iyzico, ch -> ch.queuePurge(PaymentEventTopology.DEAD_LETTER_QUEUE));
        assertAccessRefused(iyzico, ch -> ch.queueDeclare(PaymentEventTopology.QUEUE, true, false, false, null));
        assertAccessRefused(iyzico, ch -> ch.queueBind(PaymentEventTopology.QUEUE, PaymentEventTopology.EXCHANGE, "payment.#"));
        assertAccessRefused(iyzico, ch -> ch.queueUnbind(PaymentEventTopology.QUEUE, PaymentEventTopology.EXCHANGE, "payment.#"));
        assertAccessRefused(iyzico, ch -> ch.basicPublish("", PaymentEventTopology.QUEUE, null, new byte[0]));
        assertAccessRefused(iyzico, ch -> ch.basicPublish("amq.default", PaymentEventTopology.QUEUE, null, new byte[0]));
        assertAccessRefused(iyzico, ch -> ch.exchangeDelete(CargoTopology.EXCHANGE));
        assertAccessRefused(iyzico, ch -> ch.basicPublish(CargoTopology.EXCHANGE, "shipment.delivered", null, new byte[0]));
        assertAccessRefused(iyzico, ch -> ch.basicPublish(CargoTopology.SHIPMENT_REQUESTS_RETRY_EXCHANGE, CargoTopology.SHIPMENT_REQUESTS_QUEUE, null, new byte[0]));
        assertAccessRefused(iyzico, ch -> ch.basicConsume(CargoTopology.EVENTS_QUEUE, true, (t, d) -> { }, t -> { }));
    }

    @Test
    void sertlik_iyzicoExchangeBagiylaTumAnahtarlariAlamaz() throws Exception {
        assertAccessRefused(iyzico, ch -> ch.exchangeBind(PaymentEventTopology.UNROUTED_EXCHANGE, PaymentEventTopology.EXCHANGE, "#"));
        assertAccessRefused(iyzico, ch -> ch.queueBind(PaymentEventTopology.CHARGE_QUEUE, PaymentEventTopology.EXCHANGE, "payment.#"));
    }

    @Test
    void sertlik_backendKartKuyrugunuBosaltamazVeTuketemez() throws Exception {
        assertAccessRefused(backend, ch -> ch.queuePurge(PaymentEventTopology.CHARGE_QUEUE));
        assertAccessRefused(backend, ch -> ch.basicConsume(PaymentEventTopology.CHARGE_QUEUE, true, (t, d) -> { }, t -> { }));
        assertAccessRefused(backend, ch -> ch.basicGet(CargoTopology.SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE, true));
    }

    @Test
    void sertlik_panelKullanicisiYonetimIslemiYapamaz() throws Exception {
        String backendConn = null;
        for (int i = 0; i < 50 && backendConn == null; i++) {
            HttpResponse<String> list = http("rabbitmq-admin", "GET", "/api/connections?columns=name,user", null);
            for (String part : list.body().split("\\},\\{")) {
                if (part.contains("\"user\":\"" + BACKEND_USER + "\"")) {
                    backendConn = part.replaceAll(".*\"name\":\"([^\"]+)\".*", "$1");
                }
            }
            if (backendConn == null) {
                Thread.sleep(200);
            }
        }
        assertNotNull(backendConn, "backend bağlantısı listede yok");
        HttpResponse<String> kill = http(PANEL_USER, "DELETE",
                "/api/connections/" + URLEncoder.encode(backendConn, StandardCharsets.UTF_8).replace("+", "%20"), null);
        assertTrue(kill.statusCode() >= 400, "panel kullanıcısı backend bağlantısını kapatabildi: HTTP " + kill.statusCode());
        assertTrue(backend.isOpen());

        assertTrue(http(PANEL_USER, "DELETE", "/api/queues/%2F/" + PaymentEventTopology.DEAD_LETTER_QUEUE + "/contents", null).statusCode() >= 400);
        assertTrue(http(PANEL_USER, "DELETE", "/api/queues/%2F/" + PaymentEventTopology.DEAD_LETTER_QUEUE, null).statusCode() >= 400);
        assertEquals(401, http(PANEL_USER, "GET", "/api/definitions", null).statusCode());
        assertEquals(401, http(PANEL_USER, "GET", "/api/users", null).statusCode());
        assertEquals(401, http(PANEL_USER, "PUT", "/api/permissions/%2F/" + PANEL_USER,
                "{\"configure\":\".*\",\"write\":\".*\",\"read\":\".*\"}").statusCode());
        assertEquals(401, http(PANEL_USER, "PUT", "/api/users/" + PANEL_USER,
                "{\"password\":\"x\",\"tags\":\"administrator\"}").statusCode());
    }

    @Test
    void sertlik_backendVeIyzicoYonetimArayuzuneGiremez() throws Exception {
        assertEquals(401, http(BACKEND_USER, "GET", "/api/overview", null).statusCode());
        assertEquals(401, http(IYZICO_USER, "GET", "/api/overview", null).statusCode());
    }

    // ==== kabulEdilenRisk_*: planın bıraktığı yetkiler (bugünkü davranışı belgeler) ==============

    /** Varsayılan exchange'e yazma (tekrar deneme/DLQ için gerekli) konu iznini atlar: backend kendi ödeme kuyruğuna olay koyabilir. */
    @Test
    void kabulEdilenRisk_backendVarsayilanExchangeIleKendiKuyruguna_OdemeOlayiKoyabilir() throws Exception {
        publishConfirmed(backend, "", PaymentEventTopology.QUEUE, "{\"type\":\"PaymentSucceeded\"}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(await(admin, PaymentEventTopology.QUEUE));
    }

    /** Aynı yetkiyle backend iyzico.charge-requests'e konu izni olmadan komut bırakabilir (komutu zaten backend üretir). */
    @Test
    void kabulEdilenRisk_backendVarsayilanExchangeIleKartKuyruguna_Yazabilir() throws Exception {
        publishConfirmed(backend, "", PaymentEventTopology.CHARGE_QUEUE, "{}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(await(admin, PaymentEventTopology.CHARGE_QUEUE));
    }

    /** Backend iyzico.charge-requests'i silemez: bekleyen ödeme komutları yerinde kalır (veri kaybı yok). */
    @Test
    void sertlik_backendKartKuyrugunuSilemez_BekleyenKomutlarKalir() throws Exception {
        try {
            publishConfirmed(admin, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY, CARD_COMMAND);
            awaitMessageCount(PaymentEventTopology.CHARGE_QUEUE, 1);
            assertAccessRefused(backend, ch -> ch.queueDelete(PaymentEventTopology.CHARGE_QUEUE));
            assertEquals(1, messageCount(PaymentEventTopology.CHARGE_QUEUE), "bekleyen komut kaybolmamalı");
        } finally {
            runInitScripts();
        }
    }

    // ---- Paylaşılan her ad: backend, iyzico ve review_ai silemez, etkin olarak tanımlayamaz (configure ^$) -----------

    private static final String[] SHARED_EXCHANGES = {PaymentEventTopology.EXCHANGE, PaymentEventTopology.UNROUTED_EXCHANGE,
            CargoTopology.EXCHANGE, CargoTopology.UNROUTED_EXCHANGE, CargoTopology.SHIPMENT_REQUESTS_DEAD_LETTER_EXCHANGE,
            CargoTopology.SHIPMENT_REQUESTS_RETRY_EXCHANGE, REVIEWS, REVIEWS_UNROUTED, REVIEWS_DLX};

    private static final String[] SHARED_QUEUES = {PaymentEventTopology.QUEUE, PaymentEventTopology.DEAD_LETTER_QUEUE,
            PaymentEventTopology.retryQueue(1), PaymentEventTopology.retryQueue(2), PaymentEventTopology.retryQueue(3),
            CargoTopology.EVENTS_QUEUE, CargoTopology.EVENTS_DEAD_LETTER_QUEUE, CargoTopology.EVENTS_ROUTE.retryQueue(1),
            CargoTopology.EVENTS_ROUTE.retryQueue(2), CargoTopology.EVENTS_ROUTE.retryQueue(3),
            PaymentEventTopology.CHARGE_QUEUE, PaymentEventTopology.UNROUTED_QUEUE, CargoTopology.UNROUTED_QUEUE,
            CargoTopology.SHIPMENT_REQUESTS_QUEUE, CargoTopology.SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE,
            SUMMARY_REQUESTS, SUMMARY_REQUESTS_DLQ, REVIEWS_UNROUTED, REVIEW_AI_EVENTS, REVIEW_AI_EVENTS + ".dlq",
            REVIEW_AI_EVENTS + ".retry.1", REVIEW_AI_EVENTS + ".retry.2", REVIEW_AI_EVENTS + ".retry.3"};

    /** configure izni olmayan servis kullanıcıları (cargo kendi init-cargo-user.sh'sinde de ^$). */
    private static Connection serviceConnection(String user) {
        return switch (user) {
            case BACKEND_USER -> backend;
            case IYZICO_USER -> iyzico;
            case REVIEW_AI_USER -> reviewAi;
            default -> throw new IllegalArgumentException(user);
        };
    }

    static Stream<Arguments> userAndSharedExchange() {
        return Stream.of(BACKEND_USER, IYZICO_USER, REVIEW_AI_USER).flatMap(user -> Arrays.stream(SHARED_EXCHANGES).map(name -> Arguments.of(user, name)));
    }

    static Stream<Arguments> userAndSharedQueue() {
        return Stream.of(BACKEND_USER, IYZICO_USER, REVIEW_AI_USER).flatMap(user -> Arrays.stream(SHARED_QUEUES).map(name -> Arguments.of(user, name)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("userAndSharedExchange")
    void sertlik_paylasilanExchangeSilinemezVeTanimlanamaz(String user, String exchange) throws Exception {
        Connection connection = serviceConnection(user);
        try {
            assertAccessRefused(connection, ch -> ch.exchangeDelete(exchange));
            assertAccessRefused(connection, ch -> ch.exchangeDeclare(exchange, "topic", true));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.exchangeDeclarePassive(exchange); // reddedilmediyse burada düşer; betikler aşağıda geri kurar
            } catch (Exception gone) {
                runInitScripts();
            }
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("userAndSharedQueue")
    void sertlik_paylasilanKuyrukSilinemezVeTanimlanamaz(String user, String queue) throws Exception {
        Connection connection = serviceConnection(user);
        try {
            assertAccessRefused(connection, ch -> ch.queueDelete(queue));
            assertAccessRefused(connection, ch -> ch.queueDeclare(queue, true, false, false, null));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.queueDeclarePassive(queue);
            } catch (Exception gone) {
                runInitScripts();
            }
        }
    }

    /**
     * Konu izinleri exchange'e bağlı kayıtlardır: exchange silinince RabbitMQ onları da siler ve "kayıt yoksa her
     * anahtar serbest" kuralı devreye girer. v1'de iyzico ve backend configure izniyle payments'ı silip yeniden
     * tanımlayabiliyordu. Artık silme reddedilir ve konu izinleri yerinde kalır.
     */
    @ParameterizedTest
    @ValueSource(strings = {"iyzico", "backend"})
    void ACIK_paymentsSilinipYenidenTanimlanincaKonuIzinleriKalir(String deleter) throws Exception {
        try {
            assertAccessRefused(deleter.equals("iyzico") ? iyzico : backend,
                    ch -> ch.exchangeDelete(PaymentEventTopology.EXCHANGE));
            assertAccessRefused(backend, ch -> ch.basicPublish(PaymentEventTopology.EXCHANGE, "payment.succeeded", null,
                    "{\"type\":\"PaymentSucceeded\"}".getBytes(StandardCharsets.UTF_8)));
            assertAccessRefused(iyzico, ch -> ch.basicPublish(PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY, null, new byte[0]));
        } finally {
            runInitScripts();
        }
    }

    /** Aynısı cargo için: backend "cargo"yu silemez; backend shipment.* uyduramaz, cargo komut yayınlayamaz. */
    @Test
    void ACIK_cargoSilinipYenidenTanimlanincaKonuIzinleriKalir() throws Exception {
        try {
            assertAccessRefused(backend, ch -> ch.exchangeDelete(CargoTopology.EXCHANGE));
            assertAccessRefused(backend, ch -> ch.basicPublish(CargoTopology.EXCHANGE, "shipment.delivered", null, new byte[0]));
            assertAccessRefused(cargo, ch -> ch.basicPublish(CargoTopology.EXCHANGE, CargoTopology.SHIPMENT_CREATE_ROUTING_KEY, null, new byte[0]));
        } finally {
            runInitScripts();
        }
    }

    /** iyzico payments exchange'ini silemez; backend'in payment.# bağı kalır ve olaylar backend'e ulaşır. */
    @Test
    void sertlik_iyzicoPaymentsExchangeiniSilemez_BackendBagiKalir() throws Exception {
        try {
            assertAccessRefused(iyzico, ch -> ch.exchangeDelete(PaymentEventTopology.EXCHANGE));
            publishConfirmed(iyzico, PaymentEventTopology.EXCHANGE, "payment.succeeded", "{}".getBytes(StandardCharsets.UTF_8));
            assertNotNull(await(admin, PaymentEventTopology.QUEUE), "olay backend'e ulaşmalı (bağ yerinde)");
        } finally {
            runInitScripts();
        }
    }

    /** Backend payments.unrouted exchange'ine (fanout: konu izni uygulanmaz) yazamaz. */
    @Test
    void sertlik_backendPaymentsUnroutedaDogrudanYazamaz() throws Exception {
        assertAccessRefused(backend, ch ->
                ch.basicPublish(PaymentEventTopology.UNROUTED_EXCHANGE, "payment.succeeded", null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    /** Konu izni ifadesinde "$" sondaki satır sonundan önce de eşleşir (PCRE): izin verilir ama hiçbir bağa uymaz. */
    @Test
    void not_satirSonluAnahtarKonuIzniniGecer_amaYonlenmez() throws Exception {
        try (Channel ch = backend.createChannel()) {
            ch.confirmSelect();
            ch.basicPublish(PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY + "\n", null, CARD_COMMAND);
            ch.waitForConfirmsOrDie(5_000);
        }
        Thread.sleep(300);
        try (Channel ch = admin.createChannel()) {
            assertNull(ch.basicGet(PaymentEventTopology.CHARGE_QUEUE, true));
            assertNotNull(ch.basicGet(PaymentEventTopology.UNROUTED_QUEUE, true));
        }
    }

    // ==== yorum yapay zekâsı (review_ai kullanıcısı, reviews exchange'i) =========================

    /** Backend özet komutunu yayınlar; komut yalnız review-ai.summary-requests'e düşer ve review_ai okur. */
    @Test
    void yorum_backendOzetKomutu_reviewAiKuyruguna_ulasir() throws Exception {
        publishConfirmed(backend, REVIEWS, SUMMARY_COMMAND_KEY, "{}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(await(reviewAi, SUMMARY_REQUESTS), "komut review_ai'ye ulaşmalı");
        assertEquals(0, messageCount(REVIEWS_UNROUTED));
    }

    /** review_ai iki olay türünü yayınlar; ikisi de backend.review-ai-events'e düşer ve backend okur. */
    @ParameterizedTest
    @ValueSource(strings = {"review.summary.generated", "review.summary.failed"})
    void yorum_reviewAiOlayi_backendKuyruguna_ulasir(String routingKey) throws Exception {
        publishConfirmed(reviewAi, REVIEWS, routingKey, "{}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(await(backend, REVIEW_AI_EVENTS), "olay backend'e ulaşmalı");
    }

    /** Servis geçersiz komutu reject(requeue=false) ile reddeder; broker onu reviews.dlx üzerinden DLQ'ya taşır. */
    @Test
    void yorum_reddedilenKomut_DLQyaDuser() throws Exception {
        publishConfirmed(backend, REVIEWS, SUMMARY_COMMAND_KEY, "bozuk".getBytes(StandardCharsets.UTF_8));
        try (Channel ch = reviewAi.createChannel()) {
            GetResponse got = null;
            for (int i = 0; i < 50 && got == null; i++) {
                got = ch.basicGet(SUMMARY_REQUESTS, false);
                if (got == null) {
                    Thread.sleep(100);
                }
            }
            assertNotNull(got, "komut kuyrukta yok");
            ch.basicReject(got.getEnvelope().getDeliveryTag(), false);
        }
        awaitMessageCount(SUMMARY_REQUESTS_DLQ, 1);
        assertEquals(0, messageCount(SUMMARY_REQUESTS));
    }

    /** Bağı olmayan anahtar kaybolmaz: alternate-exchange ile reviews.unrouted'a düşer. */
    @Test
    void yorum_yonlenmeyenMesaj_reviewsUnroutedaDuser() throws Exception {
        publishConfirmed(admin, REVIEWS, "bilinmeyen.anahtar", "{}".getBytes(StandardCharsets.UTF_8));
        awaitMessageCount(REVIEWS_UNROUTED, 1);
    }

    /** Backend yapay zekâ sonucu uyduramaz (konu izni yalnız commands.review-summary.generate). */
    @ParameterizedTest
    @ValueSource(strings = {"review.summary.generated", "review.summary.failed", "commands.review.moderate", "#",
            "commands.review-summary.generate.x"})
    void yorum_sertlik_backendReviewsaYalnizOzetKomutuYayinlar(String routingKey) throws Exception {
        assertAccessRefused(backend, ch -> ch.basicPublish(REVIEWS, routingKey, null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    /** review_ai komut yayınlayamaz, başka olay türü uyduramaz. */
    @ParameterizedTest
    @ValueSource(strings = {SUMMARY_COMMAND_KEY, "review.summary.generated.x", "review.moderation.decided", "#",
            "payment.succeeded"})
    void yorum_sertlik_reviewAiYalnizOzetSonucuYayinlar(String routingKey) throws Exception {
        assertAccessRefused(reviewAi, ch -> ch.basicPublish(REVIEWS, routingKey, null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    /** review_ai ödeme ve kargo exchange'lerine, varsayılan exchange'e ("" → kart kuyruğu) ve DLX'e yazamaz. */
    @ParameterizedTest
    @ValueSource(strings = {PaymentEventTopology.EXCHANGE, CargoTopology.EXCHANGE, "", REVIEWS_DLX, REVIEWS_UNROUTED,
            CargoTopology.SHIPMENT_REQUESTS_RETRY_EXCHANGE})
    void yorum_sertlik_reviewAiBaskaExchangeYazamaz(String exchange) throws Exception {
        String routingKey = exchange.isEmpty() ? PaymentEventTopology.CHARGE_QUEUE : "review.summary.generated";
        assertAccessRefused(reviewAi, ch -> ch.basicPublish(exchange, routingKey, null, "{}".getBytes(StandardCharsets.UTF_8)));
    }

    /** review_ai kart komutlarını, kargo komutlarını, backend olaylarını ve kendi DLQ'sunu okuyamaz. */
    @ParameterizedTest
    @ValueSource(strings = {PaymentEventTopology.CHARGE_QUEUE, CargoTopology.SHIPMENT_REQUESTS_QUEUE,
            PaymentEventTopology.QUEUE, CargoTopology.EVENTS_QUEUE, REVIEW_AI_EVENTS, SUMMARY_REQUESTS_DLQ, REVIEWS_UNROUTED})
    void yorum_sertlik_reviewAiBaskaKuyrukOkuyamaz(String queue) throws Exception {
        assertAccessRefused(reviewAi, ch -> ch.basicGet(queue, true));
    }

    /** review_ai kendi kuyruğunu kart komutlarına bağlayamaz (configure ^$). */
    @Test
    void yorum_sertlik_reviewAiBagKuramaz() throws Exception {
        try {
            assertAccessRefused(reviewAi, ch -> ch.queueBind(SUMMARY_REQUESTS, PaymentEventTopology.EXCHANGE,
                    PaymentEventTopology.CHARGE_ROUTING_KEY));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.queueUnbind(SUMMARY_REQUESTS, PaymentEventTopology.EXCHANGE, PaymentEventTopology.CHARGE_ROUTING_KEY);
            }
        }
    }

    /** Backend yapay zekâ komut kuyruğunu okuyamaz; kendi olay kuyruğunu başka anahtara bağlayamaz. */
    @Test
    void yorum_sertlik_backendKomutKuyrugunuOkuyamaz_BagKuramaz() throws Exception {
        assertAccessRefused(backend, ch -> ch.basicGet(SUMMARY_REQUESTS, true));
        try {
            assertAccessRefused(backend, ch -> ch.queueBind(REVIEW_AI_EVENTS, REVIEWS, "#"));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.queueUnbind(REVIEW_AI_EVENTS, REVIEWS, "#");
            }
        }
    }

    /** iyzico ve cargo reviews exchange'ine yazamaz, yorum kuyruklarını okuyamaz. */
    @ParameterizedTest
    @ValueSource(strings = {IYZICO_USER, CARGO_USER})
    void yorum_sertlik_digerServislerYorumKaynaklarinaErisemez(String user) throws Exception {
        Connection connection = user.equals(IYZICO_USER) ? iyzico : cargo;
        assertAccessRefused(connection, ch -> ch.basicPublish(REVIEWS, "review.summary.generated", null, new byte[0]));
        assertAccessRefused(connection, ch -> ch.basicGet(SUMMARY_REQUESTS, true));
        assertAccessRefused(connection, ch -> ch.basicGet(REVIEW_AI_EVENTS, true));
    }

    // ==== yorum_qa_*: Tester'ın ek kırma denemeleri (P11) ========================================

    /**
     * Exchange-to-exchange bağı: hedefte yazma, kaynakta okuma izni ister. review_ai'nin yazabildiği tek exchange
     * "reviews"; okuyabildiği exchange yok. payments/cargo trafiğini reviews'a (ya da tersini) aktaramaz.
     */
    @ParameterizedTest
    @MethodSource("exchangeBindAttempts")
    void yorum_qa_exchangeBagiKurulamaz(String user, String destination, String source, String routingKey) throws Exception {
        Connection connection = user.equals(REVIEW_AI_USER) ? reviewAi : backend;
        try {
            assertAccessRefused(connection, ch -> ch.exchangeBind(destination, source, routingKey));
        } finally {
            try (Channel ch = admin.createChannel()) {
                ch.exchangeUnbind(destination, source, routingKey);
            }
        }
    }

    static Stream<Arguments> exchangeBindAttempts() {
        return Stream.of(
                Arguments.of(REVIEW_AI_USER, REVIEWS, PaymentEventTopology.EXCHANGE, "#"),
                Arguments.of(REVIEW_AI_USER, REVIEWS, CargoTopology.EXCHANGE, "#"),
                Arguments.of(REVIEW_AI_USER, REVIEWS, REVIEWS, "review.summary.#"),
                Arguments.of(REVIEW_AI_USER, PaymentEventTopology.EXCHANGE, REVIEWS, "#"),
                Arguments.of(REVIEW_AI_USER, REVIEWS, "amq.topic", "#"),
                // backend payments'a yazabilir ama reviews'ı okuyamaz: komutları ödeme exchange'ine aktaramaz.
                Arguments.of(BACKEND_USER, PaymentEventTopology.EXCHANGE, REVIEWS, "#"),
                Arguments.of(BACKEND_USER, REVIEWS, PaymentEventTopology.EXCHANGE, "#"),
                Arguments.of(BACKEND_USER, REVIEWS, REVIEWS_UNROUTED, "#"));
    }

    /** review_ai yerleşik exchange'lere (amq.topic vb.) de yazamaz: write ^reviews$. */
    @ParameterizedTest
    @ValueSource(strings = {"amq.topic", "amq.direct", "amq.fanout", "amq.headers", "amq.match", "amq.rabbitmq.trace"})
    void yorum_qa_reviewAiYerlesikExchangelereYazamaz(String exchange) throws Exception {
        assertAccessRefused(reviewAi, ch -> ch.basicPublish(exchange, "review.summary.generated", null, new byte[0]));
    }

    /** review_ai varsayılan exchange ile KENDİ kuyruğuna, DLQ'suna ya da backend kuyruklarına da mesaj bırakamaz. */
    @ParameterizedTest
    @ValueSource(strings = {SUMMARY_REQUESTS, SUMMARY_REQUESTS_DLQ, REVIEW_AI_EVENTS, "backend.review-ai-events.retry.1"})
    void yorum_qa_reviewAiVarsayilanExchangeIleHicbirKuyrugaYazamaz(String queue) throws Exception {
        assertAccessRefused(reviewAi, ch -> ch.basicPublish("", queue, null, new byte[0]));
    }

    /** review_ai etiketsiz: yönetim HTTP API'sine giremez (kuyruk/kullanıcı bilgisi göremez). */
    @Test
    void yorum_qa_reviewAiYonetimArayuzuneGiremez() throws Exception {
        String auth = Base64.getEncoder().encodeToString((REVIEW_AI_USER + ":" + REVIEW_AI_PASSWORD).getBytes(StandardCharsets.UTF_8));
        for (String path : new String[]{"/api/overview", "/api/queues", "/api/users"}) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(RABBIT.getHttpUrl() + path))
                    .header("Authorization", "Basic " + auth).GET().build();
            try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
                int status = client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
                assertEquals(401, status, path);
            }
        }
    }

    /**
     * NOT (yeşil, davranışı belgeler): konu izni "$"ı sondaki satır sonundan önce de eşleşir. Ödemedeki
     * not_satirSonluAnahtarKonuIzniniGecer_amaYonlenmez'in tersine burada bağ "review.summary.#" olduğu için
     * "review.summary.generated\n" anahtarlı mesaj backend.review-ai-events'e ULAŞIR. Yetki yükseltmesi değil
     * (review_ai bu olayı zaten yayınlayabilir); ama P13'te backend olay türünü yönlendirme anahtarından değil
     * "type" özelliğinden/gövdeden almalı, anahtara güvenmemelidir.
     */
    @Test
    void not_yorum_satirSonluOlayAnahtari_konuIzniniGecer_veBackendKuyruguna_ulasir() throws Exception {
        publishConfirmed(reviewAi, REVIEWS, "review.summary.generated\n", "{}".getBytes(StandardCharsets.UTF_8));
        GetResponse got = await(backend, REVIEW_AI_EVENTS);
        assertNotNull(got, "satır sonlu anahtar backend kuyruğuna ulaşmadı");
        assertEquals("review.summary.generated\n", got.getEnvelope().getRoutingKey());
    }

    /**
     * NOT (yeşil, davranışı belgeler): RabbitMQ'da queue.purge okuma izni ister. review_ai kendi komut kuyruğunu
     * tek komutla boşaltabilir (bekleyen bütün özet istekleri kaybolur). Okuma izni tüketim için şart; P13'te
     * cevapsız kalan istek backend'de yeniden üretilebilir olmalı.
     */
    @Test
    void not_yorum_reviewAiKendiKomutKuyrugunuBosaltabilir() throws Exception {
        publishConfirmed(backend, REVIEWS, SUMMARY_COMMAND_KEY, "{}".getBytes(StandardCharsets.UTF_8));
        awaitMessageCount(SUMMARY_REQUESTS, 1);
        try (Channel ch = reviewAi.createChannel()) {
            ch.queuePurge(SUMMARY_REQUESTS);
        }
        assertEquals(0, messageCount(SUMMARY_REQUESTS));
    }

    // ==== yardımcılar ===========================================================================

    private interface ChannelAction {
        void run(Channel channel) throws Exception;
    }

    private static void assertAccessRefused(Connection connection, ChannelAction action) throws Exception {
        Channel channel = connection.createChannel();
        try {
            action.run(channel);
            channel.basicQos(0);
        } catch (java.io.IOException | ShutdownSignalException expected) {
            // kanal kapandı
        }
        ShutdownSignalException close = channel.getCloseReason();
        if (close == null) {
            channel.close();
        }
        assertNotNull(close, "kanal ACCESS_REFUSED ile kapanmalıydı, işlem kabul edildi");
        assertFalse(close.isHardError(), "bağlantı değil kanal kapanmalı");
        AMQP.Channel.Close reason = (AMQP.Channel.Close) close.getReason();
        assertEquals(403, reason.getReplyCode(), reason.getReplyText());
        assertTrue(connection.isOpen());
    }

    private static void publishConfirmed(Connection connection, String exchange, String routingKey, byte[] body) throws Exception {
        try (Channel ch = connection.createChannel()) {
            ch.confirmSelect();
            ch.basicPublish(exchange, routingKey, null, body);
            ch.waitForConfirmsOrDie(5_000);
        }
    }

    private static int messageCount(String queue) throws Exception {
        try (Channel ch = admin.createChannel()) {
            return ch.queueDeclarePassive(queue).getMessageCount();
        }
    }

    private static void awaitMessageCount(String queue, int expected) throws Exception {
        int count = -1;
        for (int i = 0; i < 50 && count != expected; i++) {
            count = messageCount(queue);
            if (count != expected) {
                Thread.sleep(100);
            }
        }
        assertEquals(expected, count, queue + " kuyruğundaki mesaj sayısı");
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
        return null;
    }

    private static HttpResponse<String> http(String user, String method, String path, String body) throws Exception {
        String password = switch (user) {
            case PANEL_USER -> PANEL_PASSWORD;
            case BACKEND_USER -> BACKEND_PASSWORD;
            case IYZICO_USER -> IYZICO_PASSWORD;
            default -> ADMIN_PASSWORD;
        };
        String name = user.equals("rabbitmq-admin") ? ADMIN_USER : user;
        String auth = Base64.getEncoder().encodeToString((name + ":" + password).getBytes(StandardCharsets.UTF_8));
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
        return RabbitTestBroker.connect(RABBIT, user, password);
    }
}
