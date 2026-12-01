package com.sarikaya.e_ticaret.payment.events;

import com.rabbitmq.client.Channel;
import com.sarikaya.e_ticaret.messaging.BrokerTopology;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * RabbitMQ'ya ulaşılabiliyor ve gereken topoloji kurulu mu? 2D ödeme yalnızca RabbitMQ ile gider; RabbitMQ
 * kapalıyken ödeme isteği outbox'ta bekler ve müşteriye "ödemeler geçici olarak alınamıyor" denir. Birkaç
 * saniyede bir bağlantı denenir ve {@link BrokerTopology#verify} ile exchange/kuyrukların varlığı passive
 * olarak sorulur. Bağlantı yoksa, cevap gecikirse (ağ asılı kaldıysa) ya da bir exchange/kuyruk eksikse
 * (kurulum betiği docker/rabbitmq/*.sh çalışmamış) kapalı sayılır.
 */
@Component
public class PaymentBroker {
    private static final Logger log = LoggerFactory.getLogger(PaymentBroker.class);
    static final Duration CHECK_TIMEOUT = Duration.ofSeconds(3);

    private final ConnectionFactory connections;
    private final Clock clock;
    private final ExecutorService checker = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private volatile CompletableFuture<Boolean> running;
    /** null: çalışıyor. Dolu: o andan beri ulaşılamıyor. Açılışta henüz bilinmediği için çalışıyor sayılır. */
    private volatile Instant downSince;

    @Autowired
    public PaymentBroker(ConnectionFactory connections) {
        this(connections, Clock.systemUTC());
    }

    PaymentBroker(ConnectionFactory connections, Clock clock) {
        this.connections = connections;
        this.clock = clock;
    }

    public boolean isUp() {
        return downSince == null;
    }

    public Instant downSince() {
        return downSince;
    }

    @Scheduled(fixedDelayString = "${payment.broker-check-ms:5000}")
    public void check() {
        if (running == null || running.isDone()) {
            running = CompletableFuture.supplyAsync(this::canConnect, checker);
        }
        boolean up;
        try {
            up = running.get(CHECK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); // uygulama kapanıyor: bayrak korunur, durum "ulaşılamıyor" sayılır
            up = false;
        } catch (ExecutionException | TimeoutException slowOrFailed) {
            up = false; // asılı kalan deneme arka planda bitince bir sonraki kontrol yenisini başlatır
        }
        record(up);
    }

    void record(boolean up) {
        if (up && downSince != null) {
            log.info("RabbitMQ'ya yeniden ulaşıldı ({} sn kapalıydı); 2D ödemeler devam ediyor",
                    Duration.between(downSince, clock.instant()).toSeconds());
            downSince = null;
        } else if (!up && downSince == null) {
            downSince = clock.instant();
            log.error("RabbitMQ'ya ulaşılamıyor: 2D ödemeler alınamıyor, istekler outbox'ta bekliyor");
        }
    }

    private boolean canConnect() {
        try (Connection connection = connections.createConnection();
             Channel channel = connection.createChannel(false)) {
            BrokerTopology.verify(channel);
            return connection.isOpen();
        } catch (IOException missingTopology) {
            // Eksik nesne kanalı 404 ile kapatır; kapanmış kanalın close() hatası buraya bastırılmış olarak eklenir.
            if (downSince == null) {
                log.error("RabbitMQ topolojisi eksik (docker/rabbitmq/*.sh çalıştırılmalı): {}", reason(missingTopology));
            }
            return false;
        } catch (TimeoutException | RuntimeException unreachable) {
            return false;
        }
    }

    /** RabbitMQ'nun gerekçesi (ör. "NOT_FOUND - no queue 'x' in vhost '/'"); yalnızca nesne adını içerir. */
    private static String reason(IOException failure) {
        Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
        return cause.getMessage();
    }
}
