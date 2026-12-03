package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.sarikaya.e_ticaret.payment.events.DeadLetters;
import com.sarikaya.e_ticaret.payment.events.MessageRetries;
import com.sarikaya.e_ticaret.payment.events.PaymentBroker;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.payment.outbox.OutboxMessage;
import com.sarikaya.e_ticaret.payment.outbox.OutboxMessageRepository;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ChannelProxy;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.Network;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kanal, gönderim ile onay beklemesi arasında kapanırsa Spring kapalı kanalın yerine yenisini açar; yeni kanalda
 * bekleyen mesaj olmadığından bekleme başarılı döner. Mesaj kaybolduğu hâlde "gönderildi" sayılmamalıdır.
 */
class ConfirmLossIntegrationTest {
    private static final String NO_EXCHANGE = "yok-boyle-exchange";
    private static final String PAYLOAD = "{\"request\":{\"amount\":10,\"card\":{\"number\":\"test\"}}}";
    private static RabbitMQContainer container;
    private static CachingConnectionFactory connections;

    @BeforeAll
    static void start() throws Exception {
        container = RabbitTestBroker.container(Network.newNetwork());
        container.start();
        connections = new CachingConnectionFactory(container.getHost(), container.getAmqpPort());
        connections.setUsername(RabbitTestBroker.ADMIN_USER);
        connections.setPassword(RabbitTestBroker.ADMIN_PASSWORD);
        connections.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.SIMPLE);
        new RabbitTemplate(connections).execute(channel -> {
            channel.queueDeclare(PaymentEventTopology.QUEUE, true, false, false, null);
            channel.queueDeclare(PaymentEventTopology.DEAD_LETTER_QUEUE, true, false, false, null);
            return null;
        });
    }

    @AfterAll
    static void stop() {
        connections.destroy();
        container.stop();
    }

    @Test
    void outboxKeepsTheMessageAndTheCard() {
        OutboxMessage row = row();
        relay(new ClosingTemplate(), row).publishPending();

        assertNull(row.getPublishedAt());
        assertEquals(PAYLOAD, row.getPayload(), "onaysız mesajın kartı silinmez");
        assertNotNull(row.getLastError());
    }

    /** Kapanan kanalın ardından aynı bağlantı fabrikasıyla normal yayın çalışmaya devam eder. */
    @Test
    void nextAttemptSucceeds() {
        OutboxMessage row = row();
        relay(new ClosingTemplate(), row).publishPending();
        row.setExchange("");
        row.setRoutingKey(PaymentEventTopology.QUEUE);
        RabbitTemplate healthy = new RabbitTemplate(connections);
        relay(healthy, row).publishPending();

        assertNotNull(row.getPublishedAt());
        assertFalse(row.getPayload().contains("card"));
        assertEquals(PAYLOAD, new String(healthy.receive(PaymentEventTopology.QUEUE, 5_000).getBody()));
    }

    @Test
    void retryFailsSoTheListenerKeepsTheOriginal() {
        MessageRetries retries = new MessageRetries(new ClosingTemplate());
        assertThrows(RuntimeException.class, () -> retries.handleFailure(message("retry"), new RuntimeException("x"), true));
    }

    @Test
    void cachedChannelClosedBeforeSendIsReplaced() {
        ConfirmedPublisherProbe probe = new ConfirmedPublisherProbe();
        assertDoesNotThrow(() -> new MessageRetries(probe).handleFailure(message("önce"), new RuntimeException("x"), true));
        assertTrue(probe.sent);
    }

    @Test
    void replayLeavesTheDeadLetterInPlace() {
        String id = "dlq-" + UUID.randomUUID();
        RabbitTemplate healthy = new RabbitTemplate(connections);
        healthy.send("", PaymentEventTopology.DEAD_LETTER_QUEUE, message(id));
        DeadLetters closing = new DeadLetters(new ClosingTemplate(), JsonMapper.builder().build());

        assertThrows(RuntimeException.class, () -> closing.replay(id));

        Message left = healthy.receive(PaymentEventTopology.DEAD_LETTER_QUEUE, 5_000);
        assertNotNull(left, "onaylanmayan mesaj DLQ'da kalmalı");
        assertEquals(id, left.getMessageProperties().getMessageId());
    }

    private static Message message(String id) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(id);
        properties.setHeaders(new java.util.HashMap<>(Map.of()));
        return new Message("{}".getBytes(), properties);
    }

    private static OutboxMessage row() {
        OutboxMessage row = new OutboxMessage();
        row.setId(UUID.randomUUID());
        row.setExchange("payments");
        row.setRoutingKey("k");
        row.setType("t");
        row.setPayload(PAYLOAD);
        row.setCreatedAt(Instant.now());
        return row;
    }

    private static OutboxRelay relay(RabbitTemplate rabbit, OutboxMessage row) {
        OutboxMessageRepository repository = mock(OutboxMessageRepository.class);
        when(repository.lockUnpublished(any())).thenReturn(List.of(row));
        PaymentBroker broker = mock(PaymentBroker.class);
        when(broker.isUp()).thenReturn(true);
        return new OutboxRelay(repository, rabbit, new TransactionTemplate(mock(PlatformTransactionManager.class)), broker);
    }

    private static void pause() {
        try {
            Thread.sleep(500); // broker'ın kanalı kapatması istemciye ulaşsın
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Her yayını olmayan exchange'e çevirir (RabbitMQ kanalı kapatır) ve onay beklemesinden önce kapanmayı bekler. */
    private static class ClosingTemplate extends RabbitTemplate {
        ClosingTemplate() {
            super(connections);
        }

        @Override
        public void send(String exchange, String routingKey, Message message) {
            super.send(NO_EXCHANGE, routingKey, message);
            pause();
        }

        @Override
        public <T> T execute(ChannelCallback<T> action) {
            return super.execute(channel -> action.doInRabbit((Channel) closing(channel)));
        }

        private static Object closing(Channel target) {
            return Proxy.newProxyInstance(ConfirmLossIntegrationTest.class.getClassLoader(), new Class<?>[]{ChannelProxy.class}, (p, method, args) -> {
                try {
                    if (method.getName().equals("basicPublish")) {
                        target.basicPublish(NO_EXCHANGE, (String) args[1], (AMQP.BasicProperties) args[2], (byte[]) args[3]);
                        pause();
                        return null;
                    }
                    Object result = method.invoke(target, args);
                    return method.getName().equals("getTargetChannel") ? closingRaw((Channel) result) : result;
                } catch (InvocationTargetException e) {
                    throw e.getTargetException();
                }
            });
        }

        private static final Map<Channel, Object> RAW = new java.util.concurrent.ConcurrentHashMap<>();

        private static Object closingRaw(Channel raw) {
            return raw == null ? null : RAW.computeIfAbsent(raw, r -> Proxy.newProxyInstance(
                    ConfirmLossIntegrationTest.class.getClassLoader(), new Class<?>[]{Channel.class}, (p, method, args) -> {
                try {
                    if (method.getName().equals("basicPublish")) {
                        r.basicPublish(NO_EXCHANGE, (String) args[1], (AMQP.BasicProperties) args[2], (byte[]) args[3]);
                        pause();
                        return null;
                    }
                    return method.invoke(r, args);
                } catch (InvocationTargetException e) {
                    throw e.getTargetException();
                }
            }));
        }
    }

    /** Gönderim bloğuna girilir girilmez önbellekteki kanalı kapatır; yayın yeni kanalla sürmelidir. */
    private static class ConfirmedPublisherProbe extends RabbitTemplate {
        private boolean sent;

        ConfirmedPublisherProbe() {
            super(connections);
        }

        @Override
        public <T> T invoke(OperationsCallback<T> action, com.rabbitmq.client.ConfirmCallback acks,
                            com.rabbitmq.client.ConfirmCallback nacks) {
            return super.invoke(operations -> {
                super.execute(channel -> {
                    ((ChannelProxy) channel).getTargetChannel().abort();
                    return null;
                });
                return action.doInRabbit(operations);
            }, acks, nacks);
        }

        @Override
        public void send(String exchange, String routingKey, Message message) {
            super.send(exchange, routingKey, message);
            sent = true;
        }
    }
}
