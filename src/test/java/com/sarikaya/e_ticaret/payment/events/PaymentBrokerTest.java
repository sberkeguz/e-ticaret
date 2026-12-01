package com.sarikaya.e_ticaret.payment.events;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.sarikaya.e_ticaret.messaging.BrokerTopology;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentBrokerTest {
    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @Test
    void reachableBrokerWithWholeTopologyIsUp() throws Exception {
        Channel channel = topologyChannel();
        PaymentBroker broker = new PaymentBroker(factoryWith(channel), Clock.fixed(NOW, ZoneOffset.UTC));

        broker.check();

        assertTrue(broker.isUp());
        assertNull(broker.downSince());
        // Tanım yapılmaz, yalnızca var olduğu (passive) sorulur: topolojinin sahibi docker/rabbitmq/*.sh.
        for (String exchange : BrokerTopology.EXCHANGES) {
            verify(channel).exchangeDeclarePassive(exchange);
        }
        for (String queue : BrokerTopology.QUEUES) {
            verify(channel).queueDeclarePassive(queue);
        }
    }

    /** Bağlantı açılsa da bir exchange ya da kuyruk yoksa (kurulum betiği çalışmamış) 2D ödeme alınamaz. */
    @Test
    void missingTopologyCountsAsDown() throws Exception {
        Channel channel = topologyChannel();
        when(channel.queueDeclarePassive("backend.payment-events"))
                .thenThrow(new IOException("NOT_FOUND - no queue 'backend.payment-events' in vhost '/'"));
        PaymentBroker broker = new PaymentBroker(factoryWith(channel), Clock.fixed(NOW, ZoneOffset.UTC));

        broker.check();

        assertFalse(broker.isUp());
        assertEquals(NOW, broker.downSince());
    }

    private static Channel topologyChannel() throws IOException {
        Channel channel = mock(Channel.class);
        when(channel.exchangeDeclarePassive(anyString())).thenReturn(mock(AMQP.Exchange.DeclareOk.class));
        when(channel.queueDeclarePassive(anyString())).thenReturn(mock(AMQP.Queue.DeclareOk.class));
        return channel;
    }

    private static ConnectionFactory factoryWith(Channel channel) {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        Connection connection = mock(Connection.class);
        when(connection.isOpen()).thenReturn(true);
        when(connection.createChannel(false)).thenReturn(channel);
        when(factory.createConnection()).thenReturn(connection);
        return factory;
    }

    @Test
    void unreachableBrokerIsDownSinceFirstFailureUntilItReturns() {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        when(factory.createConnection()).thenThrow(new AmqpConnectException(new ConnectException("refused")));
        PaymentBroker broker = new PaymentBroker(factory, Clock.fixed(NOW, ZoneOffset.UTC));

        broker.check();
        broker.check();

        assertFalse(broker.isUp());
        assertEquals(NOW, broker.downSince(), "ilk başarısız denemeden beri kapalı");

        broker.record(true);
        assertTrue(broker.isUp());
    }

    @Test
    void hangingConnectionAttemptCountsAsDown() {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        when(factory.createConnection()).thenAnswer(invocation -> {
            Thread.sleep(PaymentBroker.CHECK_TIMEOUT.toMillis() + 1_000);
            return mock(Connection.class);
        });
        PaymentBroker broker = new PaymentBroker(factory, Clock.fixed(NOW, ZoneOffset.UTC));

        broker.check();

        assertFalse(broker.isUp());
    }
}
