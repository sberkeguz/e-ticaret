package com.sarikaya.e_ticaret.shipment.messaging;

import com.sarikaya.e_ticaret.payment.events.RetryRoute;

/**
 * Kargo mesajlaşmasının (sözleşme v1) exchange ve kuyruk adları.
 *
 * Topoloji sahibi: docker/rabbitmq/*.sh (init-cargo-user.sh kargo exchange'lerini ve komut kuyruğunu,
 * init-app-users.sh backend'in olay kuyruklarını kurar). Backend hiçbir exchange, kuyruk ya da bağ
 * tanımlamaz ve tanımlama izni yoktur; yalnızca var olduklarını BrokerTopology ile passive olarak sorar.
 * cargo-service de (CargoTopology.cs) yalnızca passive olarak sorar. Argümanlar betikte durur ve canlı
 * broker'daki değerlerle birebir aynı kalmalıdır; aksi hâlde betik PRECONDITION_FAILED ile durur.
 *
 * Komut (backend → cargo-service): {@link #SHIPMENT_CREATE_ROUTING_KEY} → {@link #SHIPMENT_REQUESTS_QUEUE}.
 * Olaylar (cargo-service → backend): "shipment.*" → {@link #EVENTS_QUEUE} (backend'in kendi kuyruğu).
 *
 * Yeni bir ad eklersen betiğe, izin tablosuna ve BrokerTopology'ye de ekle; RabbitPermissionsIntegrationTest
 * eksikliği yakalar.
 */
public final class CargoTopology {
    public static final String EXCHANGE = "cargo";
    public static final String UNROUTED_EXCHANGE = "cargo.unrouted";
    public static final String UNROUTED_QUEUE = "cargo.unrouted";

    public static final String SHIPMENT_CREATE_ROUTING_KEY = "commands.shipment.create";
    public static final String SHIPMENT_REQUESTS_QUEUE = "cargo.shipment-requests";
    public static final String SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE = SHIPMENT_REQUESTS_QUEUE + ".dlq";

    /**
     * Komut kuyruğunun adlı dead-letter exchange'i (direct, durable). Varsayılan exchange ("") kullanılmaz:
     * cargo kullanıcısının "" üzerinde yazma izni olsaydı her kuyruğa (ör. iyzico.charge-requests) mesaj bırakabilirdi.
     */
    public static final String SHIPMENT_REQUESTS_DEAD_LETTER_EXCHANGE = "cargo.dlx";
    /** cargo-service'in tanınmayan hatada sayaçlı kopyayı komut kuyruğuna geri yayınladığı exchange (direct, durable). */
    public static final String SHIPMENT_REQUESTS_RETRY_EXCHANGE = "cargo.retry";

    /** Backend'in gönderi olayı kuyruğu; tekrar deneme ve DLQ adları buradan türer. */
    public static final String EVENTS_QUEUE = "backend.shipment-events";
    public static final RetryRoute EVENTS_ROUTE = new RetryRoute(EVENTS_QUEUE);
    public static final String EVENTS_DEAD_LETTER_QUEUE = EVENTS_ROUTE.deadLetterQueue();

    private CargoTopology() {
    }
}
