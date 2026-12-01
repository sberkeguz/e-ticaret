package com.sarikaya.e_ticaret.payment.outbox;

import com.sarikaya.e_ticaret.payment.events.PaymentBroker;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RabbitMQ'ya ulaşılamıyorken ya da topoloji eksikken (PaymentBroker kapalı) outbox turu hiçbir şey
 * göndermeye çalışmaz: satırlar dokunulmadan bekler, deneme sayısı artmaz.
 */
class OutboxRelayBrokerDownTest {
    private final OutboxMessageRepository repository = mock(OutboxMessageRepository.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final PaymentBroker broker = mock(PaymentBroker.class);
    private final OutboxRelay relay = new OutboxRelay(repository, rabbit, transactions, broker);

    @Test
    void brokerDownLeavesRowsWaiting() {
        when(broker.isUp()).thenReturn(false);

        relay.publishPending();

        verify(transactions, never()).execute(any());
        verifyNoInteractions(repository, rabbit);
    }

    @Test
    void brokerUpRunsTheBatch() {
        when(broker.isUp()).thenReturn(true);

        relay.publishPending();

        verify(transactions).execute(any());
    }
}
