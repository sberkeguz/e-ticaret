package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.payment.events.MessageRetries;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** QA: düzeltmelerin dinleyici tarafı (Docker gerektirmez). */
class ReviewAiFixesQaTest {

    /**
     * Boş message_id ayrıştırmada kabul edilir. Geçici hatadan sonra bekleme kuyruğundan dönen mesaj yine
     * işlenmelidir; dinleyicinin koyduğu sabit kimlik yüzünden gövdeyle çelişip DLQ'ya gitmemelidir.
     */
    @Test
    void blankMessageIdSurvivesATransientFailure() {
        ReviewAiEventHandler handler = mock(ReviewAiEventHandler.class);
        doThrow(new DataAccessResourceFailureException("db")).doNothing().when(handler).handle(any());
        ReviewAiEventListener listener = new ReviewAiEventListener(handler, org.mockito.Mockito.mock(ReviewAnalysisHandler.class), org.mockito.Mockito.mock(ProductTypeHandler.class), org.mockito.Mockito.mock(QuestionCheckHandler.class),
                new MessageRetries(mock(RabbitTemplate.class)), JsonMapper.builder().build());
        MessageProperties properties = new MessageProperties();
        properties.setMessageId("");
        properties.setReceivedRoutingKey(ReviewAiTopology.GENERATED_ROUTING_KEY);
        Message message = new Message(ReviewAiEventsTest.generated(n -> { }).getBytes(StandardCharsets.UTF_8), properties);

        listener.onMessage(message);
        properties.setReceivedRoutingKey(ReviewAiTopology.EVENTS_QUEUE); // bekleme kuyruğundan dönüş
        listener.onMessage(message);

        verify(handler, times(2)).handle(any());
    }

    @Test
    void outOfMemoryIsNotSwallowed() {
        ReviewAiEventHandler handler = mock(ReviewAiEventHandler.class);
        doThrow(new OutOfMemoryError("deneme")).when(handler).handle(any());
        MessageProperties properties = new MessageProperties();
        properties.setReceivedRoutingKey(ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertThrows(OutOfMemoryError.class, () -> new ReviewAiEventListener(handler, org.mockito.Mockito.mock(ReviewAnalysisHandler.class), org.mockito.Mockito.mock(ProductTypeHandler.class), org.mockito.Mockito.mock(QuestionCheckHandler.class),
                new MessageRetries(mock(RabbitTemplate.class)), JsonMapper.builder().build()).onMessage(
                new Message(ReviewAiEventsTest.generated(n -> { }).getBytes(StandardCharsets.UTF_8), properties)));
    }
}
