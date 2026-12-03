package com.sarikaya.e_ticaret.payment.events;

import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MessageRetriesTest {
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final RabbitOperations operations = mock(RabbitOperations.class);
    private final Channel channel = mock(Channel.class);
    private final MessageRetries retries = new MessageRetries(rabbit);

    MessageRetriesTest() {
        when(rabbit.invoke(any())).thenAnswer(invocation -> {
            RabbitOperations.OperationsCallback<?> callback = invocation.getArgument(0);
            return callback.doInRabbit(operations);
        });
        when(channel.isOpen()).thenReturn(true);
        when(operations.execute(any())).thenAnswer(invocation -> {
            ChannelCallback<?> callback = invocation.getArgument(0);
            return callback.doInRabbit(channel);
        });
    }

    @Test
    void firstFailureWaitsFiveSecondsThenThirtyThenTwoMinutes() {
        assertEquals("backend.payment-events.retry.1", retryAfter(0));
        assertEquals("backend.payment-events.retry.2", retryAfter(1));
        assertEquals("backend.payment-events.retry.3", retryAfter(2));
    }

    /** Sayı gönderenden gelebilir: negatifse hiç tekrar edilmemiş sayılır. */
    @Test
    void negativeRetryCountCountsAsZero() {
        for (int count : new int[]{-1, Integer.MIN_VALUE}) {
            org.mockito.Mockito.clearInvocations(operations);
            Message message = message(0);
            message.getMessageProperties().setHeader(MessageRetries.RETRY_COUNT, count);

            retries.handleFailure(message, new RuntimeException("geçici"), true);

            verify(operations).send(eq(""), eq("backend.payment-events.retry.1"), any(Message.class));
            assertEquals(1, message.getMessageProperties().getHeaders().get(MessageRetries.RETRY_COUNT));
        }
    }

    @Test
    void afterThreeRetriesMessageGoesToDeadLetters() {
        assertEquals("backend.payment-events.dlq", retryAfter(3));
    }

    @Test
    void permanentFailureGoesStraightToDeadLetters() {
        Message message = message(0);

        retries.handleFailure(message, PaymentEventException.deadLetter("ikinci ödeme"), false);

        verify(operations).send(eq(""), eq("backend.payment-events.dlq"), any(Message.class));
        assertEquals("ikinci ödeme", message.getMessageProperties().getHeaders().get(MessageRetries.ERROR));
    }

    @Test
    void messageIsLetGoOnlyAfterRabbitConfirms() throws Exception {
        retries.handleFailure(message(0), new RuntimeException("db yok"), true);

        InOrder order = inOrder(operations, channel);
        order.verify(operations).send(eq(""), any(), any(Message.class));
        order.verify(channel).waitForConfirmsOrDie(anyLong());
    }

    @Test
    void shipmentEventsUseTheirOwnRetryAndDeadLetterQueues() {
        RetryRoute route = new RetryRoute("backend.shipment-events");

        assertEquals("backend.shipment-events.retry.1", retryAfter(0, route));
        assertEquals("backend.shipment-events.retry.2", retryAfter(1, route));
        assertEquals("backend.shipment-events.retry.3", retryAfter(2, route));
        assertEquals("backend.shipment-events.dlq", retryAfter(3, route));
    }

    @Test
    void permanentShipmentFailureGoesStraightToShipmentDeadLetters() {
        Message message = message(0);

        retries.handleFailure(message, new IllegalStateException("bozuk olay"), false,
                new RetryRoute("backend.shipment-events"));

        verify(operations).send(eq(""), eq("backend.shipment-events.dlq"), any(Message.class));
    }

    @Test
    void oldSignatureStillUsesPaymentRoute() {
        assertEquals(RetryRoute.PAYMENT_EVENTS.deadLetterQueue(), "backend.payment-events.dlq");
        assertEquals("backend.payment-events.retry.2", RetryRoute.PAYMENT_EVENTS.retryQueue(2));
    }

    private String retryAfter(int retriesSoFar, RetryRoute route) {
        org.mockito.Mockito.clearInvocations(operations);
        retries.handleFailure(message(retriesSoFar), new RuntimeException("geçici"), true, route);
        ArgumentCaptor<String> queue = ArgumentCaptor.forClass(String.class);
        verify(operations).send(eq(""), queue.capture(), any(Message.class));
        return queue.getValue();
    }

    private String retryAfter(int retriesSoFar) {
        org.mockito.Mockito.clearInvocations(operations);
        retries.handleFailure(message(retriesSoFar), new RuntimeException("geçici"), true);
        ArgumentCaptor<String> queue = ArgumentCaptor.forClass(String.class);
        verify(operations).send(eq(""), queue.capture(), any(Message.class));
        return queue.getValue();
    }

    private static Message message(int retriesSoFar) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId("m-1");
        if (retriesSoFar > 0) {
            properties.setHeader(MessageRetries.RETRY_COUNT, retriesSoFar);
        }
        return new Message("{}".getBytes(), properties);
    }
}
