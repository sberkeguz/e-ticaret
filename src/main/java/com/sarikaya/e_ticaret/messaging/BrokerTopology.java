package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.Channel;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.shipment.messaging.CargoTopology;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Backend'in çalışmak için var olmasını beklediği RabbitMQ exchange'leri ve kuyrukları.
 *
 * Topolojinin sahibi docker/rabbitmq/*.sh kurulum betikleridir (yönetici kullanıcıyla çalışır). Backend
 * hiçbir şey tanımlamaz ve tanımlama (configure) izni yoktur; yalnızca {@link #verify} ile nesnelerin var
 * olduğunu passive declare ile sorar. Biri eksikse RabbitMQ kanalı 404 (NOT_FOUND) ile kapatır ve verify
 * IOException fırlatır.
 *
 * RabbitMQ 4'te passive declare de izin ister: kullanıcının o ada okuma ya da yazma izni yoksa 403 alınır
 * (PassiveDeclarePermissionsIntegrationTest). Bu yüzden liste yalnız backend'in yazdığı exchange'leri
 * (payments, cargo) ve okuma izni olduğu kuyrukları (olay kuyrukları, DLQ'ları ve bekleme kuyrukları) içerir.
 * Bekleme kuyrukları bilerek listededir: biri eksikse MessageRetries'ın varsayılan exchange ("") ile yayını
 * onay alır ama mesaj sessizce kaybolurdu; eksiklik broker'ı kapalı gösterir. iyzico.charge-requests,
 * cargo.shipment-requests ve *.unrouted buradan sorulamaz (okuma izni bilerek yok); onları aynı betik aynı
 * çalıştırmada kurar.
 */
public final class BrokerTopology {
    public static final List<String> EXCHANGES = List.of(PaymentEventTopology.EXCHANGE, CargoTopology.EXCHANGE);

    public static final List<String> QUEUES = queues();

    private BrokerTopology() {
    }

    private static List<String> queues() {
        List<String> queues = new ArrayList<>(List.of(PaymentEventTopology.QUEUE, PaymentEventTopology.DEAD_LETTER_QUEUE));
        for (int attempt = 1; attempt <= PaymentEventTopology.RETRY_DELAYS.size(); attempt++) {
            queues.add(PaymentEventTopology.retryQueue(attempt));
        }
        queues.add(CargoTopology.EVENTS_QUEUE);
        queues.add(CargoTopology.EVENTS_DEAD_LETTER_QUEUE);
        for (int attempt = 1; attempt <= PaymentEventTopology.RETRY_DELAYS.size(); attempt++) {
            queues.add(CargoTopology.EVENTS_ROUTE.retryQueue(attempt));
        }
        return List.copyOf(queues);
    }

    /**
     * Her exchange'i ve kuyruğu passive olarak sorar. İlk eksik nesnede IOException fırlar ve RabbitMQ kanalı
     * kapatır; çağıran bu kanalı bir daha kullanmamalıdır.
     */
    public static void verify(Channel channel) throws IOException {
        for (String exchange : EXCHANGES) {
            channel.exchangeDeclarePassive(exchange);
        }
        for (String queue : QUEUES) {
            channel.queueDeclarePassive(queue);
        }
    }
}
