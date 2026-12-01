package com.sarikaya.e_ticaret.payment;

import com.sarikaya.e_ticaret.messaging.RabbitQueueDepths;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlertRepository;
import com.sarikaya.e_ticaret.payment.events.DeadLetters;
import com.sarikaya.e_ticaret.payment.events.PaymentBroker;
import com.sarikaya.e_ticaret.payment.outbox.OutboxMessageRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * payment.unrouted.messages: payments.unrouted kuyruğundaki (hiçbir bağa uymayan, ör. bağı kaldırılmış
 * ödeme komutu) mesaj sayısı. 0'dan büyükse Grafana uyarır. Backend'in bu kuyruğa okuma izni yoktur (kart
 * komutları orada durabilir); sayı yönetim API'sinden izleme kullanıcısıyla okunur (RabbitQueueDepths).
 */
class PaymentHealthMetricsUnroutedTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final PaymentBroker broker = mock(PaymentBroker.class);
    private final RabbitQueueDepths depths = mock(RabbitQueueDepths.class);

    PaymentHealthMetricsUnroutedTest() {
        new PaymentHealthMetrics(registry, mock(DeadLetters.class), mock(PaymentAlertRepository.class), broker,
                mock(OutboxMessageRepository.class), depths);
    }

    @Test
    void countsUnroutedMessagesWhenBrokerIsUp() {
        when(broker.isUp()).thenReturn(true);
        when(depths.messages("payments.unrouted")).thenReturn(2L);

        assertEquals(2.0, gauge());
    }

    @Test
    void brokerDownGivesNoValueWithoutAsking() {
        when(broker.isUp()).thenReturn(false);

        assertTrue(Double.isNaN(gauge()));
        verify(depths, never()).messages(anyString());
    }

    @Test
    void unknownCountGivesNoValue() {
        when(broker.isUp()).thenReturn(true);
        when(depths.messages("payments.unrouted")).thenThrow(new IllegalStateException("HTTP 404"));

        assertTrue(Double.isNaN(gauge()));
    }

    private double gauge() {
        return registry.get("payment.unrouted.messages").gauge().value();
    }
}
