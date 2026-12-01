package com.sarikaya.e_ticaret.payment.events;

import java.time.Duration;
import java.util.List;

/**
 * Ödeme exchange'lerinin ve kuyruklarının adları.
 *
 * Topoloji sahibi: docker/rabbitmq/*.sh (init-app-users.sh). Backend hiçbir exchange, kuyruk ya da bağ
 * tanımlamaz ve tanımlama izni yoktur; açılışta ve birkaç saniyede bir yalnızca var olduklarını
 * BrokerTopology ile passive olarak sorar (eksikse PaymentBroker kapalı sayılır). Yeni bir ad eklersen
 * betiğe, izin tablosuna ve BrokerTopology'ye de ekle; RabbitPermissionsIntegrationTest eksikliği yakalar.
 */
public final class PaymentEventTopology {
    public static final String EXCHANGE = "payments";
    public static final String UNROUTED_EXCHANGE = "payments.unrouted";
    public static final String UNROUTED_QUEUE = "payments.unrouted";

    public static final String QUEUE = "backend.payment-events";
    public static final String DEAD_LETTER_QUEUE = QUEUE + ".dlq";

    /**
     * 2D ödeme isteği (komut): backend gönderir, iyzico-service işler. Olay anahtarlarından ("payment.#")
     * ayrı tutulur ki backend kendi komutunu geri almasın. Kuyruğu kurulum betiği tanımlar; iyzico-service
     * kapalıyken bile istek kuyrukta bekler.
     */
    public static final String CHARGE_ROUTING_KEY = "commands.payment.charge";
    public static final String CHARGE_QUEUE = "iyzico.charge-requests";

    /** Denemeler arası bekleme giderek uzar. Sırası önemli: i. tekrar i. kuyruktan geçer. */
    public static final List<Duration> RETRY_DELAYS = List.of(
            Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofMinutes(2));

    private PaymentEventTopology() {
    }

    public static String retryQueue(int attempt) {
        return QUEUE + ".retry." + attempt;
    }
}
