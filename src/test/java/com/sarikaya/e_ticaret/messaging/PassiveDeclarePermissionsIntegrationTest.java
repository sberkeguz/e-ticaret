package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ShutdownSignalException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.Network;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RabbitMQ 4'te passive declare de izin ister: kullanıcının o ada okuma ya da yazma izni yoksa kanal 403
 * (ACCESS_REFUSED) ile kapanır. Bu yüzden BrokerTopology yalnız backend'in izinli olduğu adları sorar ve
 * backend'in okuyamadığı kuyrukların boyu (ör. kart komutlarının durduğu payments.unrouted) passive declare
 * ile ölçülemez. Kurulum betiklerinden bağımsızdır: izinler init-app-users.sh'deki backend satırıyla elle
 * verilir (bekleme kuyrukları .retry.1-3 okunabilir; .retry.4 gibi listede olmayan ad yine reddedilir).
 * Aynısı init-review-ai-user.sh'deki review_ai satırıyla: yorum servisi açılışta yalnız kendi komut kuyruğunu
 * ve yayın yaptığı reviews exchange'ini pasif olarak sorabilir.
 */
class PassiveDeclarePermissionsIntegrationTest {
    private static final Network NETWORK = Network.newNetwork();
    private static final RabbitMQContainer RABBIT = RabbitTestBroker.container(NETWORK);
    private static Connection admin;
    private static Connection backend;
    private static Connection reviewAi;

    @BeforeAll
    static void setUp() throws Exception {
        RABBIT.start();
        admin = RabbitTestBroker.connect(RABBIT, RabbitTestBroker.ADMIN_USER, RabbitTestBroker.ADMIN_PASSWORD);
        try (Channel ch = admin.createChannel()) {
            for (String exchange : new String[]{"payments", "payments.unrouted", "cargo", "cargo.unrouted",
                    "reviews", "reviews.unrouted", "reviews.dlx"}) {
                ch.exchangeDeclare(exchange, "topic", true);
            }
            for (String queue : new String[]{"backend.payment-events", "backend.payment-events.dlq",
                    "backend.payment-events.retry.1", "backend.payment-events.retry.4", "payments.unrouted",
                    "iyzico.charge-requests",
                    "cargo.shipment-requests", "cargo.shipment-requests.dlq", "cargo.unrouted",
                    "backend.review-ai-events", "backend.review-ai-events.dlq", "backend.review-ai-events.retry.3",
                    "review-ai.summary-requests", "review-ai.summary-requests.dlq", "reviews.unrouted"}) {
                ch.queueDeclare(queue, true, false, false, null);
            }
        }
        exec("rabbitmqctl", "add_user", "passive_probe", "passive_probe_password");
        exec("rabbitmqctl", "set_permissions", "-p", "/", "passive_probe",
                "^$", "^(amq\\.default|payments|cargo|reviews)$",
                "^backend\\.((payment|shipment|review-ai)-events(\\.dlq|\\.retry\\.[1-3])?|review-ai-status)$");
        backend = RabbitTestBroker.connect(RABBIT, "passive_probe", "passive_probe_password");
        exec("rabbitmqctl", "add_user", "review_ai_probe", "review_ai_probe_password");
        exec("rabbitmqctl", "set_permissions", "-p", "/", "review_ai_probe",
                "^$", "^reviews$", "^review-ai\\.summary-requests$");
        reviewAi = RabbitTestBroker.connect(RABBIT, "review_ai_probe", "review_ai_probe_password");
    }

    @AfterAll
    static void tearDown() throws Exception {
        for (Connection c : new Connection[]{admin, backend, reviewAi}) {
            if (c != null && c.isOpen()) {
                c.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"payments", "cargo", "reviews"})
    void passiveExchangeDeclareWorksWithWritePermission(String exchange) throws Exception {
        try (Channel ch = backend.createChannel()) {
            ch.exchangeDeclarePassive(exchange);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"payments.unrouted", "cargo.unrouted", "reviews.unrouted", "reviews.dlx"})
    void passiveExchangeDeclareIsRefusedWithoutPermission(String exchange) throws Exception {
        assertRefused(ch -> ch.exchangeDeclarePassive(exchange));
    }

    @ParameterizedTest
    @ValueSource(strings = {"backend.payment-events", "backend.payment-events.dlq", "backend.payment-events.retry.1",
            "backend.review-ai-events", "backend.review-ai-events.dlq", "backend.review-ai-events.retry.3"})
    void passiveQueueDeclareWorksWithReadPermission(String queue) throws Exception {
        try (Channel ch = backend.createChannel()) {
            ch.queueDeclarePassive(queue);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"backend.payment-events.retry.4", "payments.unrouted", "iyzico.charge-requests",
            "cargo.shipment-requests", "cargo.shipment-requests.dlq", "cargo.unrouted",
            "review-ai.summary-requests", "review-ai.summary-requests.dlq", "reviews.unrouted"})
    void passiveQueueDeclareIsRefusedWithoutPermission(String queue) throws Exception {
        assertRefused(ch -> ch.queueDeclarePassive(queue));
    }

    @Test
    void reviewAiPassivelyChecksItsOwnQueueAndExchange() throws Exception {
        try (Channel ch = reviewAi.createChannel()) {
            ch.queueDeclarePassive("review-ai.summary-requests");
            ch.exchangeDeclarePassive("reviews");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"review-ai.summary-requests.dlq", "reviews.unrouted", "backend.review-ai-events",
            "iyzico.charge-requests", "cargo.shipment-requests", "backend.payment-events"})
    void reviewAiPassiveQueueDeclareIsRefusedWithoutPermission(String queue) throws Exception {
        assertRefused(reviewAi, ch -> ch.queueDeclarePassive(queue));
    }

    @ParameterizedTest
    @ValueSource(strings = {"reviews.unrouted", "reviews.dlx", "payments", "cargo"})
    void reviewAiPassiveExchangeDeclareIsRefusedWithoutPermission(String exchange) throws Exception {
        assertRefused(reviewAi, ch -> ch.exchangeDeclarePassive(exchange));
    }

    private interface Action {
        void run(Channel channel) throws IOException;
    }

    private static void assertRefused(Action action) throws Exception {
        assertRefused(backend, action);
    }

    private static void assertRefused(Connection user, Action action) throws Exception {
        Channel ch = user.createChannel();
        try {
            action.run(ch);
        } catch (IOException | ShutdownSignalException expected) {
            // kanal kapandı
        }
        ShutdownSignalException close = ch.getCloseReason();
        if (close == null) {
            ch.close();
        }
        assertTrue(close != null, "passive declare izinsiz geçti");
        AMQP.Channel.Close reason = (AMQP.Channel.Close) close.getReason();
        assertEquals(403, reason.getReplyCode(), reason.getReplyText());
    }

    private static void exec(String... command) throws Exception {
        Container.ExecResult result = RABBIT.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStderr());
    }
}
