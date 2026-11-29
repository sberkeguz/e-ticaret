package com.sarikaya.e_ticaret.payment.events;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.payment.service.PaymentService;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * QA (3. tur): ödeme olay uzlaştırması gerçek PostgreSQL ve RabbitMQ ile (TestContainers).
 *  - senkron Form dönüşü ile olay işleyicisinin aynı anda çalışması (satır kilidi, deadlock, çift PAID, kayıp uyarı);
 *  - tanınmayan data.status: gerçek kuyruktan DLQ'ya, tekrar kuyruklarına girmeden, processed_messages'a yazılmadan;
 *  - aynı denemenin EXTRA_CHARGED → FAILED → SUCCEEDED zinciri kuyruktan (sıralı ve ters sıralı).
 */
@IntegrationTest
class PaymentReconciliationIntegrationQaTest {
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Autowired private PaymentService service;
    @Autowired private PaymentEventHandler handler;
    @Autowired private UserRepository users;
    @Autowired private OrderRepository orders;
    @Autowired private PaymentRepository payments;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RabbitListenerEndpointRegistry registry;
    @Autowired private RabbitTemplate rabbit;
    @MockitoBean private IyzicoServiceClient iyzicoService;

    private User user;
    private Order order;
    private Payment payment;
    private UUID started;
    private final List<String> messageIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        purgeAll();
        user = users.saveAndFlush(User.builder()
                .username("qa3-" + UUID.randomUUID().toString().substring(0, 12)).password("test").role(Role.USER).build());
        order = new Order();
        order.setUser(user);
        order.setFirstName("Test");
        order.setLastName("Buyer");
        order.setPhone("05551234567");
        order.setCity("Istanbul");
        order.setDistrict("Kadikoy");
        order.setNeighborhood("Moda");
        order.setAddress("Test adres");
        order.setTotal(new BigDecimal("10.00"));
        order.setStatus(OrderStatus.PAYMENT_PENDING);
        order = orders.saveAndFlush(order);
        started = UUID.randomUUID();
        payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.startAttempt(started);
        payment = payments.saveAndFlush(payment);
    }

    @AfterEach
    void tearDown() {
        registry.getListenerContainer("payment-events").stop();
        purgeAll();
        for (String id : messageIds) {
            jdbc.update("DELETE FROM processed_messages WHERE message_id = ?", id);
        }
        jdbc.update("DELETE FROM payment_alerts WHERE order_id = ?", order.getId());
        jdbc.update("DELETE FROM payment_attempt_outcomes WHERE order_id = ?", order.getId());
        jdbc.update("DELETE FROM payments WHERE order_id = ?", order.getId());
        orders.deleteById(order.getId());
        users.deleteById(user.getId());
    }

    // ------------------------------------------------------------------ 2. senkron yol ile olay yolu yarışı

    /**
     * Form dönüşü (SUCCEEDED) satırı kilitliyken iyzico-service aynı denemenin PaymentSucceeded olayını
     * yayınladı. Olay beklemeli; sonunda tek PAID, uyarı yok, deneme satırı olayın sırasını almış.
     */
    @Test
    void formReturnAndSameAttemptSuccessEventAtTheSameTimeCountOnceWithoutAlert() throws Exception {
        CountDownLatch inService = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(iyzicoService.completeCheckoutForm(eq(started), anyString())).thenAnswer(invocation -> {
            inService.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
            return new IyzicoServiceClient.AttemptResult(started, order.getId(), "SUCCEEDED", "iyz-s", null, "t", null, null);
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<String> callback = executor.submit(() -> service.completeCheckoutForm(started.toString(), "tok"));
            assertTrue(inService.await(10, TimeUnit.SECONDS));
            Future<?> event = executor.submit(() -> handler.handle(id("s-10"), event(started, "SUCCEEDED", 10)));
            assertThrows(TimeoutException.class, () -> event.get(500, TimeUnit.MILLISECONDS), "olay kilitte beklemeli");
            release.countDown();
            assertEquals("success", callback.get(15, TimeUnit.SECONDS));
            event.get(15, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        assertRecord(PaymentStatus.PAID, started, OrderStatus.PREPARING);
        assertEquals(List.of(), openAlerts());
        assertEquals(10L, jdbc.queryForObject("SELECT last_sequence FROM payment_attempt_outcomes WHERE attempt_id = ?",
                Long.class, started));
    }

    /**
     * Form dönüşü (SUCCEEDED, deneme A) kilitliyken eski form denemesi B'nin PaymentSucceeded olayı geldi.
     * Beklenen: A sayılır (önce kaydedildi), B için tek açık SECOND_PAYMENT uyarısı.
     */
    @Test
    void formReturnAndOtherAttemptSuccessEventAtTheSameTimeCountOneAndAlertTheOther() throws Exception {
        UUID other = UUID.randomUUID();
        CountDownLatch inService = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(iyzicoService.completeCheckoutForm(eq(started), anyString())).thenAnswer(invocation -> {
            inService.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
            return new IyzicoServiceClient.AttemptResult(started, order.getId(), "SUCCEEDED", "iyz-a", null, "t", null, null);
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<String> callback = executor.submit(() -> service.completeCheckoutForm(started.toString(), "tok"));
            assertTrue(inService.await(10, TimeUnit.SECONDS));
            Future<?> event = executor.submit(() -> handler.handle(id("b-9"), event(other, "SUCCEEDED", 9)));
            assertThrows(TimeoutException.class, () -> event.get(500, TimeUnit.MILLISECONDS));
            release.countDown();
            assertEquals("success", callback.get(15, TimeUnit.SECONDS));
            event.get(15, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        assertRecord(PaymentStatus.PAID, started, OrderStatus.PREPARING);
        assertEquals(List.of(other + "/SECOND_PAYMENT"), openAlerts());
    }

    /**
     * Ters sıra: eski deneme B'nin PaymentSucceeded olayı satırı önce alır (kayıt B'ye geçer, PAID); aynı anda
     * gelen A'nın Form dönüşü kilidi bekler. Kilidi alınca satırın attempt_id'si artık A değildir: dönüş
     * "kaydı olmayan deneme" yoluna düşer (iyzico-service'e iletilir, müşteri "pending" görür), A'nın sonucu
     * bu anda kaydedilmez. A'nın parası iyzico-service olayıyla gelir. Beklenen son durum: tek sayılan deneme
     * (B), A için tek açık uyarı; ne çift PAID ne kayıp para; deadlock yok.
     */
    @Test
    void otherAttemptEventWinsTheLockThenFormReturnIsTreatedAsSupersededAndLaterEventAlerts() throws Exception {
        UUID other = UUID.randomUUID();
        when(iyzicoService.forwardSupersededCheckoutForm(eq(started), anyString())).thenReturn(
                new IyzicoServiceClient.AttemptResult(started, order.getId(), "SUCCEEDED", "iyz-a", null, "t", null, null));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch unlock = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try (var executor = Executors.newFixedThreadPool(3)) {
            Future<?> holder = executor.submit(() -> tx.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM payments WHERE id = ? FOR UPDATE", Long.class, payment.getId());
                locked.countDown();
                try {
                    unlock.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS));
            Future<?> event = executor.submit(() -> handler.handle(id("b-9"), event(other, "SUCCEEDED", 9)));
            Thread.sleep(400);   // olay kilit kuyruğunda önde
            Future<String> callback = executor.submit(() -> service.completeCheckoutForm(started.toString(), "tok"));
            Thread.sleep(400);
            unlock.countDown();
            holder.get(15, TimeUnit.SECONDS);
            event.get(15, TimeUnit.SECONDS);
            assertEquals("pending", callback.get(15, TimeUnit.SECONDS));
        } finally {
            unlock.countDown();
        }
        assertRecord(PaymentStatus.PAID, other, OrderStatus.PREPARING);

        // iyzico-service A'nın sonucunu olay olarak yayınlar (tek başarı indeksi yüzünden VERIFYING kalır).
        handler.handle(id("a-11"), event(started, "VERIFYING", 11));
        assertRecord(PaymentStatus.PAID, other, OrderStatus.PREPARING);
        assertEquals(List.of(started + "/SECOND_PAYMENT"), openAlerts());
    }

    // ------------------------------------------------------------------ 4. tanınmayan durum → DLQ (gerçek RabbitMQ)

    @Test
    void unknownStatusGoesStraightToDeadLettersWithoutRetryAndIsNotMarkedProcessed() {
        String messageId = id("bilinmeyen");
        registry.getListenerContainer("payment-events").start();
        rabbit.send(PaymentEventTopology.EXCHANGE, "payment.partially_refunded",
                message(json(messageId, "PaymentPartiallyRefunded", started, "PARTIALLY_REFUNDED", 30), messageId));

        await("DLQ'ya düşmeli", () -> count(PaymentEventTopology.DEAD_LETTER_QUEUE) == 1);
        for (int attempt = 1; attempt <= PaymentEventTopology.RETRY_DELAYS.size(); attempt++) {
            assertEquals(0, count(PaymentEventTopology.retryQueue(attempt)), "tekrar kuyruğu " + attempt + " boş olmalı");
        }
        Message dead = rabbit.receive(PaymentEventTopology.DEAD_LETTER_QUEUE, 2000);
        assertEquals(messageId, dead.getMessageProperties().getMessageId());
        assertNull(dead.getMessageProperties().getHeaders().get("x-retry-count"), "hiç tekrar denenmemeli");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM processed_messages WHERE message_id = ?",
                Integer.class, messageId), "işlenmiş sayılmamalı (DLQ'dan yeniden gönderilince işlenebilsin)");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM payment_attempt_outcomes WHERE order_id = ?",
                Integer.class, order.getId()));
        assertRecord(PaymentStatus.PENDING, started, OrderStatus.PAYMENT_PENDING);
    }

    /** Durum metni dev ve kontrol karakterli: DLQ başlığına kısaltılmış yazılır, işleyici patlamaz. */
    @Test
    void hugeUnknownStatusIsTruncatedInTheDeadLetterHeader() {
        String messageId = id("dev-durum");
        String status = "X".repeat(5000);
        registry.getListenerContainer("payment-events").start();
        rabbit.send(PaymentEventTopology.EXCHANGE, "payment.succeeded",
                message(json(messageId, "PaymentSucceeded", started, status, 31), messageId));
        await("DLQ'ya düşmeli", () -> count(PaymentEventTopology.DEAD_LETTER_QUEUE) == 1);
        Message dead = rabbit.receive(PaymentEventTopology.DEAD_LETTER_QUEUE, 2000);
        String error = String.valueOf(dead.getMessageProperties().getHeaders().get("x-error"));
        assertTrue(error.length() < 300, "hata başlığı kısaltılmalı, uzunluk " + error.length());
    }

    // ------------------------------------------------------------------ 4. EXTRA_CHARGED → FAILED → SUCCEEDED zinciri

    @Test
    void extraChargedThenFailedThenSucceededFromTheQueueCountsTheAttemptAndClosesItsAlert() {
        registry.getListenerContainer("payment-events").start();
        publish("x-40", "PaymentExtraCharged", "EXTRA_CHARGED", 40);
        publish("f-41", "PaymentFailed", "FAILED", 41);
        publish("s-42", "PaymentSucceeded", "SUCCEEDED", 42);
        await("üç olay işlenmeli", () -> processedCount() == 3);

        assertRecord(PaymentStatus.PAID, started, OrderStatus.PREPARING);
        assertEquals(List.of(), openAlerts(), "sayılan denemenin uyarısı kapanmalı");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM payment_alerts WHERE order_id = ? AND auto_resolved",
                Integer.class, order.getId()), "EXTRA_CHARGED uyarısı açılıp sistemce kapanmalı");
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT extra_charged FROM payment_attempt_outcomes WHERE attempt_id = ?", Boolean.class, started));
    }

    @Test
    void sameChainDeliveredInReverseOrderEndsTheSameWithoutOpenAlert() {
        registry.getListenerContainer("payment-events").start();
        publish("s-42", "PaymentSucceeded", "SUCCEEDED", 42);
        publish("f-41", "PaymentFailed", "FAILED", 41);
        publish("x-40", "PaymentExtraCharged", "EXTRA_CHARGED", 40);
        await("üç olay işlenmeli", () -> processedCount() == 3);

        assertRecord(PaymentStatus.PAID, started, OrderStatus.PREPARING);
        assertEquals(List.of(), openAlerts());
        assertEquals("SUCCEEDED", jdbc.queryForObject(
                "SELECT status FROM payment_attempt_outcomes WHERE attempt_id = ?", String.class, started));
    }

    // ------------------------------------------------------------------ yardımcılar

    private void assertRecord(PaymentStatus status, UUID attempt, OrderStatus orderStatus) {
        Map<String, Object> row = jdbc.queryForMap("SELECT status, attempt_id FROM payments WHERE id = ?", payment.getId());
        assertEquals(status.name(), row.get("status"));
        assertEquals(attempt, row.get("attempt_id"));
        assertEquals(orderStatus.name(), jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, order.getId()));
    }

    private List<String> openAlerts() {
        return jdbc.queryForList("SELECT attempt_id || '/' || kind FROM payment_alerts WHERE order_id = ? AND resolved_at IS NULL"
                + " ORDER BY id", String.class, order.getId());
    }

    private int processedCount() {
        int n = 0;
        for (String id : messageIds) {
            Integer found = jdbc.queryForObject("SELECT count(*) FROM processed_messages WHERE message_id = ?", Integer.class, id);
            n += found == null ? 0 : found;
        }
        return n;
    }

    private String id(String suffix) {
        String id = "qa3-" + UUID.randomUUID().toString().substring(0, 8) + "-" + suffix;
        messageIds.add(id);
        return id;
    }

    private PaymentEvent event(UUID attempt, String status, long sequence) {
        String type = switch (status) {
            case "SUCCEEDED" -> "PaymentSucceeded";
            case "FAILED" -> "PaymentFailed";
            case "EXTRA_CHARGED" -> "PaymentExtraCharged";
            default -> "PaymentVerifying";
        };
        return new PaymentEvent(null, type, 1, Instant.now().toString(), "t",
                new PaymentEvent.Data(attempt, order.getId(), status, new BigDecimal("10.00"), "TRY", false,
                        "iyz-" + attempt.toString().substring(0, 8), "FAILED".equals(status) ? "cancelled" : null),
                sequence);
    }

    private void publish(String suffix, String type, String status, long sequence) {
        String messageId = id(suffix);
        String routingKey = switch (status) {
            case "SUCCEEDED" -> "payment.succeeded";
            case "FAILED" -> "payment.failed";
            default -> "payment.extra_charged";
        };
        rabbit.send(PaymentEventTopology.EXCHANGE, routingKey, message(json(messageId, type, started, status, sequence), messageId));
    }

    private String json(String messageId, String type, UUID attempt, String status, long sequence) {
        return """
                {"messageId":"%s","type":"%s","version":1,"occurredAt":"%s","traceId":"t",
                 "data":{"attemptId":"%s","orderId":%d,"status":"%s","amount":"10.00","currency":"TRY",
                         "threeDS":false,"iyzicoPaymentId":"iyz-%s","failureReason":%s},
                 "sequence":%d}""".formatted(messageId, type, Instant.now(), attempt, order.getId(), status,
                attempt.toString().substring(0, 8), "FAILED".equals(status) ? "\"cancelled\"" : "null", sequence);
    }

    private static Message message(String body, String messageId) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(messageId);
        properties.setContentType("application/json");
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }

    private long count(String queue) {
        Long value = rabbit.execute(channel -> (long) channel.queueDeclarePassive(queue).getMessageCount());
        return value == null ? 0 : value;
    }

    private void purgeAll() {
        rabbit.execute(channel -> channel.queuePurge(PaymentEventTopology.QUEUE));
        rabbit.execute(channel -> channel.queuePurge(PaymentEventTopology.DEAD_LETTER_QUEUE));
        for (int attempt = 1; attempt <= PaymentEventTopology.RETRY_DELAYS.size(); attempt++) {
            int n = attempt;
            rabbit.execute(channel -> channel.queuePurge(PaymentEventTopology.retryQueue(n)));
        }
    }

    private static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                fail(what);
            }
        }
        fail("Zaman aşımı: " + what);
    }
}
