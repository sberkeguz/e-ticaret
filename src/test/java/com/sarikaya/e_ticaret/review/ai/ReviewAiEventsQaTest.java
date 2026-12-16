package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.payment.events.MessageRetries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/** QA, P13: ayrıştırıcı ve dinleyicinin düşmanca girdilerle denenmesi (Docker gerektirmez). */
@ExtendWith(OutputCaptureExtension.class)
class ReviewAiEventsQaTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String KEY = ReviewAiTopology.GENERATED_ROUTING_KEY;

    // ------------------------------------------------ KVKK: metin hataya, loga, başlığa sızmaz

    /** Tırnağı eksik özet: JSON kütüphanesinin hata metni okuyamadığı sözcüğü aynen tekrarlar. */
    @Test
    void unquotedSummaryTextDoesNotLeakIntoExceptionMessage() {
        ReviewAiEventException e = assertThrows(ReviewAiEventException.class,
                () -> parse("{\"data\":{\"summary\":GizliOzetMetni cok kotu}}"));
        assertFalse(e.getMessage().contains("GizliOzetMetni"), e.getMessage());
    }

    /** Aynı yolun sonucu: x-error başlığı ve log (gerçek MessageRetries). */
    @Test
    void plainTextBodyDoesNotLeakIntoXErrorHeaderOrLog(CapturedOutput output) {
        Message message = message("GizliYorumMetniAhmetYilmaz05551112233".getBytes(StandardCharsets.UTF_8));

        listener(mock(ReviewAiEventHandler.class)).onMessage(message);

        String header = String.valueOf(message.getMessageProperties().getHeaders().get("x-error"));
        assertFalse(header.contains("GizliYorumMetni"), "x-error: " + header);
        assertFalse(output.getAll().contains("GizliYorumMetni"), "log metni içeriyor");
    }

    @Test
    void trailingTextAfterValidJsonIsRejectedWithoutLeaking() {
        ReviewAiEventException e = assertThrows(ReviewAiEventException.class,
                () -> parse(ReviewAiEventsTest.generated(n -> { }) + " GizliOzetMetni"));
        assertFalse(e.getMessage().contains("GizliOzetMetni"), e.getMessage());
    }

    @Test
    void databaseFailureTextDoesNotReachLogOrHeader(CapturedOutput output) {
        ReviewAiEventHandler handler = failing("satır: GizliYorumMetni");
        Message message = validMessage();

        listener(handler).onMessage(message);

        assertFalse(String.valueOf(message.getMessageProperties().getHeaders()).contains("GizliYorumMetni"));
        assertFalse(output.getAll().contains("GizliYorumMetni"));
        assertEquals(1, (Integer) message.getMessageProperties().getHeader("x-retry-count"));
    }

    // ------------------------------------------------ her bozuk girdi kalıcı hata (DLQ)

    @Test
    void randomlyCorruptedBytesNeverEscapeAsAnotherException() {
        byte[] valid = bytes(ReviewAiEventsTest.generated(n -> { }));
        Random random = new Random(20261202);
        for (int i = 0; i < 20_000; i++) {
            byte[] body = valid.clone();
            for (int k = random.nextInt(4); k >= 0; k--) {
                body[random.nextInt(body.length)] = (byte) random.nextInt(256);
            }
            if (i % 3 == 0) {
                body = Arrays.copyOf(body, random.nextInt(body.length));
            }
            assertValidOrDead(body);
            byte[] noise = new byte[random.nextInt(40)];
            random.nextBytes(noise);
            assertValidOrDead(noise);
        }
    }

    @Test
    void otherEncodingsEmptyHugeAndDeepBodiesAreDeadLettered() {
        String valid = ReviewAiEventsTest.generated(n -> { });
        for (String charset : new String[]{"UTF-16LE", "UTF-16BE", "UTF-16", "UTF-32LE", "UTF-32BE", "ISO-8859-9"}) {
            assertValidOrDead(valid.getBytes(Charset.forName(charset)));
        }
        assertDead(new byte[0]);
        assertDead(new byte[]{0, 0, (byte) 0xFE, (byte) 0xFF});
        assertDead(new byte[]{(byte) 0xED, (byte) 0xA0, (byte) 0x80});
        assertDead(bytes("[".repeat(200_000)));
        assertDead(bytes("{\"a\":" + "9".repeat(100_000) + "}"));
        assertDead(generated(d -> d.put("summary", "a".repeat(15_000_000))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "true", "\"42\"", "42.0", "4.2e1", "0", "-1", "9223372036854775808", "1e400",
            "[]", "{}", "NaN"})
    void productIdAndVersionAcceptOnlyPositiveLongs(String raw) {
        for (String field : new String[]{"productId", "sourceContentVersion"}) {
            String body = ReviewAiEventsTest.generated(n -> { })
                    .replaceFirst("\"" + field + "\":\\d+", "\"" + field + "\":" + raw);
            assertTrue(body.contains("\"" + field + "\":" + raw), "deneme kurulamadı: " + body);
            assertDead(bytes(body));
        }
    }

    @Test
    void fieldBoundaries() {
        assertOk(generated(d -> d.put("productId", Long.MAX_VALUE)));
        assertOk(generated(d -> d.put("basedOnReviewCount", 1)));
        assertOk(generated(d -> d.put("basedOnReviewCount", 20)));
        assertDead(generated(d -> d.put("basedOnReviewCount", 0)));
        assertDead(generated(d -> d.put("basedOnReviewCount", 21)));
        assertDead(generated(d -> d.put("basedOnReviewCount", 4294967297L))); // int'e daralsa 1 olurdu
        assertDead(generated(d -> d.put("basedOnReviewCount", BigInteger.TWO.pow(64).add(BigInteger.ONE))));
        assertOk(generated(d -> d.put("modelVersion", "m".repeat(100))));
        assertDead(generated(d -> d.put("modelVersion", "m".repeat(101))));
        assertDead(generated(d -> d.put("generatedAt", "2026-02-30T10:00:00Z")));
        assertDead(generated(d -> d.put("generatedAt", "2026-13-01T10:00:00Z")));
        assertDead(generated(d -> d.put("generatedAt", "2026-01-01T10:00:00Z\n")));
        assertDead(generated(d -> d.putNull("summary")));
    }

    @Test
    void summaryUnicodeRules() {
        assertOk(generated(d -> d.put("summary", "😀".repeat(4000))));
        assertDead(generated(d -> d.put("summary", "😀".repeat(4001))));
        assertOk(generated(d -> d.put("summary", "güzel ürün"))); // birleşen işaret
        assertOk(generated(d -> d.put("summary", "جيد"))); // RTL harf yasak değil
        String body = ReviewAiEventsTest.generated(n -> ((ObjectNode) n.get("data")).put("summary", "YER"));
        for (String half : new String[]{"d83d", "de00"}) {
            assertDead(bytes(body.replace("YER", "iyi \\" + "u" + half + " olan")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "review.summary.", "review.summary.generated.x", "REVIEW.SUMMARY.GENERATED",
            "backend.review-ai-events.dlq", "backend.review-ai-events.retry.1", "payment.succeeded"})
    void foreignRoutingKeysAreDeadLettered(String routingKey) {
        byte[] body = bytes(ReviewAiEventsTest.generated(n -> { }));
        assertFalse(assertThrows(ReviewAiEventException.class,
                () -> ReviewAiEvents.parse(JSON, body, routingKey, null, null)).retryable());
        assertFalse(assertThrows(ReviewAiEventException.class,
                () -> ReviewAiEvents.parse(JSON, body, null, null, null)).retryable());
    }

    /** Gönderenin koyduğu tekrar sayısı sonsuz tekrara yol açmamalı, dinleyiciden istisna taşmamalı. */
    @ParameterizedTest
    @ValueSource(ints = {-1, Integer.MIN_VALUE, 3, Integer.MAX_VALUE})
    void senderSuppliedRetryCountIsHarmless(int count) {
        Message message = validMessage();
        message.getMessageProperties().setHeader("x-retry-count", count);

        assertDoesNotThrow(() -> listener(failing("db")).onMessage(message));
    }

    // ------------------------------------------------ yardımcılar

    private static ReviewAiEventHandler failing(String text) {
        ReviewAiEventHandler handler = mock(ReviewAiEventHandler.class);
        doThrow(new DataAccessResourceFailureException(text)).when(handler).handle(any());
        return handler;
    }

    private static ReviewAiEventListener listener(ReviewAiEventHandler handler) {
        return new ReviewAiEventListener(handler, org.mockito.Mockito.mock(ReviewAnalysisHandler.class), org.mockito.Mockito.mock(ProductTypeHandler.class), org.mockito.Mockito.mock(QuestionCheckHandler.class), new MessageRetries(mock(RabbitTemplate.class)), JSON);
    }

    private static Message validMessage() {
        return message(bytes(ReviewAiEventsTest.generated(n -> { })));
    }

    private static Message message(byte[] body) {
        MessageProperties properties = new MessageProperties();
        properties.setReceivedRoutingKey(KEY);
        return new Message(body, properties);
    }

    private static byte[] generated(Consumer<ObjectNode> data) {
        return bytes(ReviewAiEventsTest.generated(n -> data.accept((ObjectNode) n.get("data"))));
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static ReviewAiEvent parse(String body) {
        return ReviewAiEvents.parse(JSON, bytes(body), KEY, null, null);
    }

    private static void assertOk(byte[] body) {
        assertNotNull(ReviewAiEvents.parse(JSON, body, KEY, null, null));
    }

    private static void assertDead(byte[] body) {
        assertFalse(assertThrows(ReviewAiEventException.class,
                () -> ReviewAiEvents.parse(JSON, body, KEY, null, null)).retryable());
    }

    /** Ya geçerli ya da kalıcı hata; başka bir istisna mesajı tekrar kuyruklarında boşuna dolaştırır. */
    private static void assertValidOrDead(byte[] body) {
        try {
            ReviewAiEvents.parse(JSON, body, KEY, null, null);
        } catch (Throwable t) {
            assertFalse(assertInstanceOf(ReviewAiEventException.class, t,
                    () -> HexFormat.of().formatHex(body)).retryable());
        }
    }
}
