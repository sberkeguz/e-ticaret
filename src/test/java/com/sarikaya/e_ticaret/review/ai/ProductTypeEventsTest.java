package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.payment.events.MessageRetries;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** ProductTypeClassified okuyucusu ve dinleyicideki yönlendirme (adım 15, P2). */
class ProductTypeEventsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String MID = "7a2b3c4d-5e6f-4a1b-8c9d-0e1f2a3b4c5d";
    private static final String KEY = ReviewAiTopology.PRODUCT_TYPE_CLASSIFIED_ROUTING_KEY;

    private static String body(String data) {
        return "{\"messageId\":\"" + MID + "\",\"type\":\"ProductTypeClassified\",\"version\":1,"
                + "\"occurredAt\":\"2026-12-16T03:00:00.000Z\",\"data\":" + data + "}";
    }

    private static final String OK = "{\"productId\":26,\"name\":\"Süzme Yoğurt\",\"type\":\"gıda\",\"confidence\":0.995,"
            + "\"modelVersion\":\"tur-v3\"}";

    private static ProductTypeEvents.Classified parse(String body, String key) {
        return ProductTypeEvents.parse(JSON, body.getBytes(StandardCharsets.UTF_8), key, null, null);
    }

    @Test
    void validEventIsRead() {
        ProductTypeEvents.Classified e = parse(body(OK), KEY);
        assertEquals(26, e.productId());
        assertEquals("Süzme Yoğurt", e.name());
        assertEquals("gıda", e.type());
        assertEquals(0.995, e.confidence());
        assertNull(parse(body(OK.replace("\"gıda\"", "null")), KEY).type());
        // Bekleme kuyruğundan dönüş: routing key ana kuyruğun adı.
        assertEquals(26, parse(body(OK), ReviewAiTopology.EVENTS_QUEUE).productId());
    }

    @Test
    void invalidEventsGoToDeadLetter() {
        for (String bad : new String[]{
                body(OK.replace("26", "0")), body(OK.replace("0.995", "1.5")), body(OK.replace("\"tur-v3\"", "\"tur v3!\"")),
                body(OK.replace("\"Süzme Yoğurt\"", "\"\"")), body(OK.replace("\"gıda\"", "\"<script>\"")),
                body(OK).replace("\"version\":1", "\"version\":2"), "{", "[]"}) {
            ReviewAiEventException e = assertThrows(ReviewAiEventException.class, () -> parse(bad, KEY), bad);
            assertFalse(e.retryable());
        }
        assertThrows(ReviewAiEventException.class, () -> parse(body(OK), "review.analysis.completed"));
        assertThrows(ReviewAiEventException.class, () -> ProductTypeEvents.parse(JSON,
                body(OK).getBytes(StandardCharsets.UTF_8), KEY, "ReviewAnalyzed", null));
    }

    @Test
    void listenerRoutesProductTypeEventsToTheirHandler() {
        ReviewAiEventHandler summaries = mock(ReviewAiEventHandler.class);
        ReviewAnalysisHandler analysis = mock(ReviewAnalysisHandler.class);
        ProductTypeHandler types = mock(ProductTypeHandler.class);
        ReviewAiEventListener listener = new ReviewAiEventListener(summaries, analysis, types, mock(QuestionCheckHandler.class),
                new MessageRetries(mock(RabbitTemplate.class)), JSON);
        MessageProperties props = new MessageProperties();
        props.setReceivedRoutingKey(KEY);
        listener.onMessage(new Message(body(OK).getBytes(StandardCharsets.UTF_8), props));
        verify(types).handle(any());
        verify(analysis, never()).handle(any());
        verify(summaries, never()).handle(any());
        assertTrue(ProductTypeEvents.isProductTypeMessage(JSON, body(OK).getBytes(StandardCharsets.UTF_8),
                ReviewAiTopology.EVENTS_QUEUE));
        assertFalse(ProductTypeEvents.isProductTypeMessage(JSON, "{}".getBytes(StandardCharsets.UTF_8),
                ReviewAiTopology.EVENTS_QUEUE));
    }
}
