package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Backend'in çalışmak için var olmasını beklediği RabbitMQ nesneleri; tanımlamaz, yalnızca sorar. */
class BrokerTopologyTest {

    /**
     * RabbitMQ 4'te passive declare de okuma ya da yazma izni ister (PassiveDeclarePermissionsIntegrationTest):
     * yalnız backend'in yazdığı exchange'ler ve okuduğu kuyruklar sorulabilir. Diğerleri (iyzico.charge-requests,
     * cargo.shipment-requests, *.unrouted) sorulursa 403 alınır ve broker hep kapalı görünürdü. Bekleme kuyrukları
     * listededir: biri eksikse MessageRetries'ın "" ile yayını onay alıp sessizce kaybolurdu; böyle bir durumda
     * broker kapalı sayılmalı.
     */
    @Test
    void listsOnlyNamesTheBackendMayWriteOrRead() {
        assertEquals(List.of("payments", "cargo"), BrokerTopology.EXCHANGES);
        assertEquals(List.of(
                "backend.payment-events", "backend.payment-events.dlq",
                "backend.payment-events.retry.1", "backend.payment-events.retry.2", "backend.payment-events.retry.3",
                "backend.shipment-events", "backend.shipment-events.dlq",
                "backend.shipment-events.retry.1", "backend.shipment-events.retry.2", "backend.shipment-events.retry.3"),
                BrokerTopology.QUEUES);
    }

    @Test
    void verifyOnlyDeclaresPassively() throws Exception {
        Channel channel = mock(Channel.class);
        when(channel.exchangeDeclarePassive(anyString())).thenReturn(mock(AMQP.Exchange.DeclareOk.class));
        when(channel.queueDeclarePassive(anyString())).thenReturn(mock(AMQP.Queue.DeclareOk.class));

        BrokerTopology.verify(channel);

        BrokerTopology.EXCHANGES.forEach(name -> verifyPassive(() -> verify(channel).exchangeDeclarePassive(name)));
        BrokerTopology.QUEUES.forEach(name -> verifyPassive(() -> verify(channel).queueDeclarePassive(name)));
        verify(channel, never()).exchangeDeclare(anyString(), anyString());
        verify(channel, never()).queueDeclare();
    }

    @Test
    void missingObjectFailsVerification() throws Exception {
        Channel channel = mock(Channel.class);
        when(channel.exchangeDeclarePassive("payments")).thenThrow(new IOException("NOT_FOUND"));

        assertThrows(IOException.class, () -> BrokerTopology.verify(channel));
    }

    private interface Call {
        void run() throws IOException;
    }

    private static void verifyPassive(Call call) {
        try {
            call.run();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
