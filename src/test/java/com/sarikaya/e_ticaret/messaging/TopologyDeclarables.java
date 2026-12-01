package com.sarikaya.e_ticaret.messaging;

import com.sarikaya.e_ticaret.payment.events.PaymentEventTopology;
import com.sarikaya.e_ticaret.shipment.messaging.CargoTopology;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;

import java.util.ArrayList;
import java.util.List;

import static com.sarikaya.e_ticaret.payment.events.PaymentEventTopology.CHARGE_QUEUE;
import static com.sarikaya.e_ticaret.payment.events.PaymentEventTopology.CHARGE_ROUTING_KEY;
import static com.sarikaya.e_ticaret.payment.events.PaymentEventTopology.DEAD_LETTER_QUEUE;
import static com.sarikaya.e_ticaret.payment.events.PaymentEventTopology.QUEUE;
import static com.sarikaya.e_ticaret.payment.events.PaymentEventTopology.RETRY_DELAYS;
import static com.sarikaya.e_ticaret.payment.events.PaymentEventTopology.retryQueue;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.EVENTS_DEAD_LETTER_QUEUE;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.EVENTS_QUEUE;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.EVENTS_ROUTE;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.SHIPMENT_CREATE_ROUTING_KEY;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.SHIPMENT_REQUESTS_DEAD_LETTER_EXCHANGE;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.SHIPMENT_REQUESTS_QUEUE;
import static com.sarikaya.e_ticaret.shipment.messaging.CargoTopology.SHIPMENT_REQUESTS_RETRY_EXCHANGE;

/**
 * YALNIZ TEST: backend'in a9da521'e kadar kendisinin kurduğu topolojinin birebir kopyası
 * (PaymentEventTopology.paymentEventDeclarables ve CargoTopology.cargoDeclarables). Canlı broker'daki
 * kuyruklar bu tanımlarla oluşturuldu; göç testi önce bunları kurar, sonra kurulum betiklerinin aynı
 * nesneleri 406 (PRECONDITION_FAILED) almadan ve mesajlara dokunmadan yeniden tanımladığını doğrular.
 *
 * Bilerek @Configuration değildir: Spring Boot testlerinin bileşen taramasına girmemeli (girerse backend
 * yeniden topoloji tanımlar). Kullanan test sınıfı kendi bağlamına elle kaydeder. Değiştirme: amacı eski
 * değerleri dondurmaktır.
 */
public class TopologyDeclarables {
    private static final String EXCHANGE = PaymentEventTopology.EXCHANGE;
    private static final String UNROUTED_EXCHANGE = PaymentEventTopology.UNROUTED_EXCHANGE;
    private static final String UNROUTED_QUEUE = PaymentEventTopology.UNROUTED_QUEUE;

    @Bean
    Declarables paymentEventDeclarables() {
        // IyzicoService de aynı exchange'leri aynı ayarlarla tanımlar; hangisi önce açılırsa açılsın uyumludur.
        FanoutExchange unrouted = ExchangeBuilder.fanoutExchange(UNROUTED_EXCHANGE).durable(true).build();
        Queue unroutedQueue = QueueBuilder.durable(UNROUTED_QUEUE).build();
        TopicExchange payments = ExchangeBuilder.topicExchange(EXCHANGE).durable(true).alternate(UNROUTED_EXCHANGE).build();

        // Dinleyici beklenmedik şekilde patlarsa (ör. tekrar deneme kuyruğuna da yazamazsa) mesaj DLQ'ya düşer.
        Queue main = QueueBuilder.durable(QUEUE)
                .deadLetterExchange("")
                .deadLetterRoutingKey(DEAD_LETTER_QUEUE)
                .build();
        Queue deadLetters = QueueBuilder.durable(DEAD_LETTER_QUEUE).build();

        List<Declarable> all = new ArrayList<>(List.of(
                unrouted, unroutedQueue, BindingBuilder.bind(unroutedQueue).to(unrouted),
                payments, main, deadLetters,
                BindingBuilder.bind(main).to(payments).with("payment.#")));
        Queue chargeRequests = QueueBuilder.durable(CHARGE_QUEUE).build();
        all.add(chargeRequests);
        all.add(BindingBuilder.bind(chargeRequests).to(payments).with(CHARGE_ROUTING_KEY));

        // Bekleme kuyrukları: kimse dinlemez; mesajın süresi (TTL) dolunca ana kuyruğa geri döner.
        for (int attempt = 1; attempt <= RETRY_DELAYS.size(); attempt++) {
            all.add(QueueBuilder.durable(retryQueue(attempt))
                    .ttl((int) RETRY_DELAYS.get(attempt - 1).toMillis())
                    .deadLetterExchange("")
                    .deadLetterRoutingKey(QUEUE)
                    .build());
        }
        return new Declarables(all);
    }

    @Bean
    Declarables cargoDeclarables() {
        // cargo-service ile ortak tanımlar (CargoTopology.DeclareAsync).
        FanoutExchange unrouted = ExchangeBuilder.fanoutExchange(CargoTopology.UNROUTED_EXCHANGE).durable(true).build();
        Queue unroutedQueue = QueueBuilder.durable(CargoTopology.UNROUTED_QUEUE).build();
        TopicExchange cargo = ExchangeBuilder.topicExchange(CargoTopology.EXCHANGE).durable(true).alternate(CargoTopology.UNROUTED_EXCHANGE).build();
        DirectExchange requestsDlx = ExchangeBuilder.directExchange(SHIPMENT_REQUESTS_DEAD_LETTER_EXCHANGE).durable(true).build();
        DirectExchange requestsRetry = ExchangeBuilder.directExchange(SHIPMENT_REQUESTS_RETRY_EXCHANGE).durable(true).build();
        Queue requestsDeadLetters = QueueBuilder.durable(SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE).build();
        // Yalnız bu iki argüman: x-dead-letter-exchange "cargo.dlx" ve x-dead-letter-routing-key "...dlq".
        Queue requests = QueueBuilder.durable(SHIPMENT_REQUESTS_QUEUE)
                .deadLetterExchange(SHIPMENT_REQUESTS_DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE)
                .build();

        // Backend'in olay kuyruğu: dinleyici beklenmedik şekilde patlarsa mesaj DLQ'ya düşer.
        Queue events = QueueBuilder.durable(EVENTS_QUEUE)
                .deadLetterExchange("")
                .deadLetterRoutingKey(EVENTS_DEAD_LETTER_QUEUE)
                .build();
        Queue eventDeadLetters = QueueBuilder.durable(EVENTS_DEAD_LETTER_QUEUE).build();

        List<Declarable> all = new ArrayList<>(List.of(
                unrouted, unroutedQueue, BindingBuilder.bind(unroutedQueue).to(unrouted),
                cargo, requestsDlx, requestsRetry, requestsDeadLetters,
                BindingBuilder.bind(requestsDeadLetters).to(requestsDlx).with(SHIPMENT_REQUESTS_DEAD_LETTER_QUEUE),
                requests,
                BindingBuilder.bind(requests).to(cargo).with(SHIPMENT_CREATE_ROUTING_KEY),
                BindingBuilder.bind(requests).to(requestsRetry).with(SHIPMENT_REQUESTS_QUEUE),
                events, eventDeadLetters,
                BindingBuilder.bind(events).to(cargo).with("shipment.#")));

        // Bekleme kuyrukları: kimse dinlemez; süre (TTL) dolunca mesaj olay kuyruğuna geri döner.
        for (int attempt = 1; attempt <= PaymentEventTopology.RETRY_DELAYS.size(); attempt++) {
            all.add(QueueBuilder.durable(EVENTS_ROUTE.retryQueue(attempt))
                    .ttl((int) PaymentEventTopology.RETRY_DELAYS.get(attempt - 1).toMillis())
                    .deadLetterExchange("")
                    .deadLetterRoutingKey(EVENTS_QUEUE)
                    .build());
        }
        return new Declarables(all);
    }
}
