package com.sarikaya.e_ticaret.payment;

import com.sarikaya.e_ticaret.messaging.RabbitQueueDepths;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlertRepository;
import com.sarikaya.e_ticaret.payment.events.DeadLetters;
import com.sarikaya.e_ticaret.payment.events.PaymentBroker;
import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.payment.outbox.OutboxMessageRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
class PaymentHealthMetrics {
    PaymentHealthMetrics(MeterRegistry registry, DeadLetters deadLetters, PaymentAlertRepository alerts,
                         PaymentBroker broker, OutboxMessageRepository outbox, RabbitQueueDepths depths) {
        // RabbitMQ kapalıyken sorulmaz: bağlantı denemesi asılı kalır ve tüm ölçümlerin gönderimini geciktirirdi.
        Gauge.builder("payment.events.dead_letters", () -> broker.isUp() ? safely(deadLetters::count) : Double.NaN)
                .description("DLQ'da bekleyen ödeme olayları")
                .register(registry);
        Gauge.builder("payment.alerts.open", () -> safely(alerts::countByResolvedAtIsNull))
                .description("Kapatılmamış ödeme uyarıları")
                .register(registry);
        Gauge.builder("payment.broker.up", () -> broker.isUp() ? 1 : 0)
                .description("RabbitMQ'ya ulaşılabiliyor mu (1/0). 0 iken 2D ödeme alınamaz.")
                .register(registry);
        Gauge.builder("payment.outbox.pending.age.seconds", () -> safely(() -> {
                    Instant oldest = outbox.oldestUnpublishedAt();
                    return oldest == null ? 0 : Math.max(0, Duration.between(oldest, Instant.now()).toSeconds());
                }))
                .description("Outbox'ta RabbitMQ'ya gönderilmeyi bekleyen en eski mesajın yaşı (sn)")
                .register(registry);
        // Backend'in payments.unrouted'a okuma izni yok (kart komutları orada durabilir); sayı yönetim API'sinden
        // izleme kullanıcısıyla okunur, mesajlara dokunulmaz. Kuyruk yoksa ya da sorulamazsa NaN.
        Gauge.builder("payment.unrouted.messages", () -> broker.isUp()
                        ? safely(() -> depths.messages(PaymentEventTopology.UNROUTED_QUEUE)) : Double.NaN)
                .description("payments exchange'inde hiçbir bağa uymayıp payments.unrouted kuyruğuna düşen mesajlar")
                .register(registry);
    }


    private static double safely(java.util.function.LongSupplier read) {
        try {
            return read.getAsLong();
        } catch (RuntimeException unavailable) {
            return Double.NaN;
        }
    }
}