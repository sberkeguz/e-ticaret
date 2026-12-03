package com.sarikaya.e_ticaret.payment.events;

import com.sarikaya.e_ticaret.messaging.ConfirmedPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
@Component
public class MessageRetries {
    private static final Logger log = LoggerFactory.getLogger(MessageRetries.class);
    static final String RETRY_COUNT = "x-retry-count";
    static final String ERROR = "x-error";
    private static final long CONFIRM_TIMEOUT_MS = 10_000;

    private final RabbitTemplate rabbit;

    public MessageRetries(RabbitTemplate rabbit) {
        this.rabbit = rabbit;
    }

    /** Ödeme olayları rotası (backend.payment-events). */
    public void handleFailure(Message message, Exception failure, boolean retryable) {
        handleFailure(message, failure, retryable, RetryRoute.PAYMENT_EVENTS);
    }

    /** Mesajı rotanın bir sonraki bekleme kuyruğuna ya da (tekrar hakkı bittiyse/kalıcı hataysa) DLQ'suna yazar. */
    public void handleFailure(Message message, Exception failure, boolean retryable, RetryRoute route) {
        MessageProperties properties = message.getMessageProperties();
        int retriesSoFar = retriesSoFar(properties);
        properties.setHeader(ERROR, String.valueOf(failure.getMessage()));

        boolean canRetry = retryable && retriesSoFar < PaymentEventTopology.RETRY_DELAYS.size();
        if (canRetry) {
            int next = retriesSoFar + 1;
            Duration delay = PaymentEventTopology.RETRY_DELAYS.get(retriesSoFar);
            properties.setHeader(RETRY_COUNT, next);
            send(route.retryQueue(next), message);
            log.info("Mesaj {} {} sonra tekrar denenecek ({}. tekrar): {}",
                    properties.getMessageId(), delay, next, failure.getMessage());
        } else {
            properties.setHeader("x-failed-at", Instant.now().toString());
            send(route.deadLetterQueue(), message);
            log.error("Mesaj {} DLQ'ya taşındı ({} tekrar sonra): {}",
                    properties.getMessageId(), retriesSoFar, failure.getMessage());
        }
    }

    private void send(String queue, Message message) {
        ConfirmedPublisher.send(rabbit, "", queue, message, CONFIRM_TIMEOUT_MS);
    }

    private static int retriesSoFar(MessageProperties properties) {
        Object value = properties.getHeaders().get(RETRY_COUNT);
        // Negatif sayı (gönderen koymuş olabilir) hiç tekrar edilmemiş sayılır.
        return value instanceof Number number ? Math.max(0, number.intValue()) : 0;
    }
}
