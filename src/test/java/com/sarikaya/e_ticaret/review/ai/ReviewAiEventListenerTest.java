package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.payment.events.MessageRetries;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DataIntegrityViolationException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * P13: backend.review-ai-events dinleyicisi. Geçerli olay işleyiciye gider; geçersiz olay DLQ'ya, beklenmeyen
 * hata (ör. veritabanı) yorum yapay zekâsı rotasıyla tekrar denemeye gider. Hata başlığına ve loga özet metni
 * sızmaz (veritabanı hatasının metni satırın değerlerini içerebilir).
 */
class ReviewAiEventListenerTest {
    private final ReviewAiEventHandler handler = mock(ReviewAiEventHandler.class);
    private final MessageRetries retries = mock(MessageRetries.class);
    private final ReviewAiEventListener listener =
            new ReviewAiEventListener(handler, org.mockito.Mockito.mock(ReviewAnalysisHandler.class), org.mockito.Mockito.mock(ProductTypeHandler.class), org.mockito.Mockito.mock(QuestionCheckHandler.class), retries, JsonMapper.builder().build());

    @Test
    void validEventGoesToHandler() {
        listener.onMessage(message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY));

        ArgumentCaptor<ReviewAiEvent> captured = ArgumentCaptor.forClass(ReviewAiEvent.class);
        verify(handler).handle(captured.capture());
        assertEquals("70cf1662-0ea4-53af-be8d-382a7662889d", captured.getValue().messageId());
        verify(retries, never()).handleFailure(any(), any(), anyBoolean(), any());
    }

    @Test
    void invalidEventGoesToDeadLetters() {
        Message broken = message("{bozuk", ReviewAiTopology.GENERATED_ROUTING_KEY);

        listener.onMessage(broken);

        verify(handler, never()).handle(any());
        verify(retries).handleFailure(eq(broken), any(ReviewAiEventException.class), eq(false),
                eq(ReviewAiTopology.EVENTS_ROUTE));
    }

    @Test
    void typeRoutingKeyMismatchGoesToDeadLetters() {
        Message mismatched = message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.FAILED_ROUTING_KEY);

        listener.onMessage(mismatched);

        verify(handler, never()).handle(any());
        verify(retries).handleFailure(eq(mismatched), any(), eq(false), eq(ReviewAiTopology.EVENTS_ROUTE));
    }

    @Test
    void handlerDeadLetterIsNotRetried() {
        Message valid = message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);
        doThrow(ReviewAiEventException.deadLetter("ürün yok")).when(handler).handle(any());

        listener.onMessage(valid);

        verify(retries).handleFailure(eq(valid), any(), eq(false), eq(ReviewAiTopology.EVENTS_ROUTE));
    }

    @Test
    void unexpectedFailureIsRetriedWithoutLeakingTheSummary() {
        Message valid = message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);
        doThrow(new DataIntegrityViolationException("Failing row contains (42, Müşteriler ürünün tazeliğini ...)"))
                .when(handler).handle(any());

        listener.onMessage(valid);

        ArgumentCaptor<Exception> failure = ArgumentCaptor.forClass(Exception.class);
        verify(retries).handleFailure(eq(valid), failure.capture(), eq(true), eq(ReviewAiTopology.EVENTS_ROUTE));
        assertFalse(String.valueOf(failure.getValue().getMessage()).contains("tazeliğini"),
                failure.getValue().getMessage());
    }

    @Test
    void stackOverflowGoesToDeadLettersWithOnlyTheErrorName() {
        Message valid = message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);
        doThrow(new StackOverflowError("GizliMetin")).when(handler).handle(any());

        listener.onMessage(valid);

        ArgumentCaptor<Exception> failure = ArgumentCaptor.forClass(Exception.class);
        verify(retries).handleFailure(eq(valid), failure.capture(), eq(false), eq(ReviewAiTopology.EVENTS_ROUTE));
        assertEquals("Yorum yapay zekâsı olayı işlenemedi: StackOverflowError", failure.getValue().getMessage());
    }

    /** Ör. static başlatması yığın taşmasıyla düşen sınıf sonraki mesajlarda NoClassDefFoundError verir. */
    @Test
    void otherErrorsOfOneMessageDoNotStopTheListener() {
        Message valid = message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);
        doThrow(new NoClassDefFoundError("x")).when(handler).handle(any());

        listener.onMessage(valid);

        verify(retries).handleFailure(eq(valid), any(), eq(false), eq(ReviewAiTopology.EVENTS_ROUTE));
    }

    @Test
    void jvmFailureIsNotSwallowed() {
        Message valid = message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);
        doThrow(new OutOfMemoryError()).when(handler).handle(any());

        assertThrows(OutOfMemoryError.class, () -> listener.onMessage(valid));

        verify(retries, never()).handleFailure(any(), any(), anyBoolean(), any());
    }

    /** Ortak MessageRetries message_id'yi loglar: gönderenin oraya koyduğu metin loga ulaşmamalı. */
    @Test
    void textInTheMessageIdPropertyIsNotHandedOver() {
        Message poisoned = message(ReviewAiEventsTest.generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);
        poisoned.getMessageProperties().setMessageId("GizliYorumMetni");

        listener.onMessage(poisoned);

        verify(retries).handleFailure(eq(poisoned), any(), eq(false), eq(ReviewAiTopology.EVENTS_ROUTE));
        assertEquals("invalid-message-id", poisoned.getMessageProperties().getMessageId());
    }

    private static Message message(String body, String routingKey) {
        MessageProperties properties = new MessageProperties();
        properties.setReceivedRoutingKey(routingKey);
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }
}
