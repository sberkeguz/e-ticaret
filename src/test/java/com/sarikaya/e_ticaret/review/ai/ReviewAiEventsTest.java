package com.sarikaya.e_ticaret.review.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P13: gelen yapay zekâ olaylarının katı doğrulaması. Tür gövdedeki "type"tan alınır; desenler tüm metne
 * uygulanır (sondaki \n geçmez); özet görünmez/yön karakteri ve kontrol karakteri taşıyamaz. Her ret DLQ
 * (retryable=false) demektir ve hata metni gelen değeri yazmaz.
 */
class ReviewAiEventsTest {
    private static final Path EXAMPLES = Path.of("services", "review-ai-service", "contract", "examples");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // ------------------------------------------------------------------ geçerli mesajlar

    @Test
    void generatedExampleIsParsed() {
        ReviewAiEvent event = parse(generated(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);

        ReviewSummaryGenerated g = assertInstanceOf(ReviewSummaryGenerated.class, event);
        assertEquals("70cf1662-0ea4-53af-be8d-382a7662889d", g.messageId());
        assertEquals(UUID.fromString("6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10"), g.requestId());
        assertEquals(42L, g.productId());
        assertEquals(17L, g.sourceContentVersion());
        assertTrue(g.summary().startsWith("Müşteriler ürünün tazeliğini"));
        assertEquals(20, g.basedOnReviewCount());
        assertEquals("tr-summarizer-2026.11.3", g.modelVersion());
        assertEquals(Instant.parse("2026-12-01T10:16:02.100Z"), g.generatedAt());
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", g.traceId());
    }

    @Test
    void failedExampleIsParsed() {
        ReviewAiEvent event = parse(failed(n -> { }), ReviewAiTopology.FAILED_ROUTING_KEY);

        ReviewSummaryFailed f = assertInstanceOf(ReviewSummaryFailed.class, event);
        assertEquals("56fedcf6-8152-52e0-93bb-a20da2c55827", f.messageId());
        assertEquals("MODEL_UNAVAILABLE", f.errorCode());
        assertTrue(f.retryable());
        assertNull(f.modelVersion());
        assertEquals(17L, f.sourceContentVersion());
    }

    @Test
    void unknownFieldsAreIgnored() {
        String body = generated(n -> {
            n.put("yeniAlan", "x");
            ((ObjectNode) n.get("data")).put("baskaAlan", 1);
        });
        assertInstanceOf(ReviewSummaryGenerated.class, parse(body, ReviewAiTopology.GENERATED_ROUTING_KEY));
    }

    @Test
    void retriedMessageArrivesWithQueueNameAsRoutingKey() {
        // Bekleme kuyruğundan dönen mesajın routing key'i ana kuyruğun adıdır; tür yine gövdeden alınır.
        assertInstanceOf(ReviewSummaryGenerated.class, parse(generated(n -> { }), ReviewAiTopology.EVENTS_QUEUE));
        assertInstanceOf(ReviewSummaryFailed.class, parse(failed(n -> { }), ReviewAiTopology.EVENTS_QUEUE));
    }

    @Test
    void summaryWithTurkishLettersAndEmojiIsAccepted() {
        String body = generated(n -> data(n).put("summary", "Çok beğenildi 👍 ğüşıöç İĞÜŞÖÇ."));
        assertEquals("Çok beğenildi 👍 ğüşıöç İĞÜŞÖÇ.",
                ((ReviewSummaryGenerated) parse(body, ReviewAiTopology.GENERATED_ROUTING_KEY)).summary());
    }

    @Test
    void summaryOfExactly4000CodePointsIsAccepted() {
        String max = "ğ".repeat(3999) + "👍"; // 4000 kod noktası, 4001 UTF-16 birimi
        assertInstanceOf(ReviewSummaryGenerated.class,
                parse(generated(n -> data(n).put("summary", max)), ReviewAiTopology.GENERATED_ROUTING_KEY));
    }

    // ------------------------------------------------------------------ tür ve routing key

    @Test
    void typeComesFromBodyAndMustMatchRoutingKey() {
        // Gövde "Generated" ama anahtar "failed": hangisine güvenileceği belirsiz → DLQ.
        assertDeadLetter(generated(n -> { }), ReviewAiTopology.FAILED_ROUTING_KEY);
        assertDeadLetter(failed(n -> { }), ReviewAiTopology.GENERATED_ROUTING_KEY);
    }

    @Test
    void unknownTypeOrRoutingKeyIsDeadLettered() {
        assertDeadLetter(generated(n -> n.put("type", "ReviewModerationDecided")), "review.summary.generated");
        assertDeadLetter(generated(n -> n.remove("type")), ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertDeadLetter(generated(n -> n.put("type", 5)), ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertDeadLetter(generated(n -> { }), "review.summary.other");
        assertDeadLetter(generated(n -> { }), "payment.succeeded");
        assertDeadLetter(generated(n -> { }), null);
    }

    @Test
    void amqpTypeAndMessageIdPropertiesMustAgreeWithBody() {
        String body = generated(n -> { });
        assertDeadLetter(() -> ReviewAiEvents.parse(JSON, bytes(body), ReviewAiTopology.GENERATED_ROUTING_KEY,
                ReviewAiTopology.FAILED_TYPE, null));
        assertDeadLetter(() -> ReviewAiEvents.parse(JSON, bytes(body), ReviewAiTopology.GENERATED_ROUTING_KEY,
                null, UUID.randomUUID().toString()));
        assertInstanceOf(ReviewSummaryGenerated.class, ReviewAiEvents.parse(JSON, bytes(body),
                ReviewAiTopology.GENERATED_ROUTING_KEY, ReviewAiTopology.GENERATED_TYPE,
                "70cf1662-0ea4-53af-be8d-382a7662889d"));
    }

    // ------------------------------------------------------------------ zarf

    @Test
    void unreadableOrNonObjectBodyIsDeadLettered() {
        assertDeadLetter("{bozuk", ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertDeadLetter("[]", ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertDeadLetter("null", ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertDeadLetter(generated(n -> n.remove("data")), ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertDeadLetter(generated(n -> n.put("data", "x")), ReviewAiTopology.GENERATED_ROUTING_KEY);
    }

    @Test
    void envelopeFieldsAreStrict() {
        String key = ReviewAiTopology.GENERATED_ROUTING_KEY;
        assertDeadLetter(generated(n -> n.put("version", 2)), key);
        assertDeadLetter(generated(n -> n.put("version", "1")), key);
        assertDeadLetter(generated(n -> n.remove("messageId")), key);
        assertDeadLetter(generated(n -> n.put("messageId", "70CF1662-0EA4-53AF-BE8D-382A7662889D")), key);
        assertDeadLetter(generated(n -> n.put("messageId", "70cf1662-0ea4-53af-be8d-382a7662889d\n")), key);
        assertDeadLetter(generated(n -> n.put("occurredAt", "2026-12-01T10:16:02+03:00")), key);
        assertDeadLetter(generated(n -> n.put("occurredAt", "2026-12-01T10:16:02Z\n")), key);
        assertDeadLetter(generated(n -> n.put("occurredAt", "2026-13-01T10:16:02Z")), key);
        assertDeadLetter(generated(n -> n.put("traceId", "4bf92f3577b34da6a3ce929d0e0e4736\n")), key);
    }

    @Test
    void dataIdentityFieldsAreStrict() {
        String key = ReviewAiTopology.GENERATED_ROUTING_KEY;
        assertDeadLetter(generated(n -> data(n).put("requestId", "x")), key);
        assertDeadLetter(generated(n -> data(n).put("productId", 0)), key);
        assertDeadLetter(generated(n -> data(n).put("productId", "42")), key);
        assertDeadLetter(generated(n -> data(n).put("productId", 4.5)), key);
        assertDeadLetter(generated(n -> data(n).put("sourceContentVersion", 0)), key);
        assertDeadLetter(generated(n -> data(n).remove("sourceContentVersion")), key);
    }

    // ------------------------------------------------------------------ özet metni

    @ParameterizedTest
    @ValueSource(strings = {"\u061C", "\u2060", "\u2061", "\u2062", "\u2063", "\u2064", "\u200B", "\u200C", "\u200D", "\u200E", "\u200F", "\uFEFF", "\u2028", "\u2029",
            "\u202A", "\u202B", "\u202C", "\u202D", "\u202E", "\u2066", "\u2067", "\u2068", "\u2069"})
    void invisibleAndBidiCharactersAreRejected(String forbidden) {
        assertDeadLetter(generated(n -> data(n).put("summary", "Güzel" + forbidden + "ürün")),
                ReviewAiTopology.GENERATED_ROUTING_KEY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0000", "\t", "\n", "\r", "\u001F", "\u007F", "\u0085", "\u009F"})
    void controlCharactersAreRejected(String forbidden) {
        assertDeadLetter(generated(n -> data(n).put("summary", "Güzel" + forbidden + "ürün")),
                ReviewAiTopology.GENERATED_ROUTING_KEY);
    }

    @Test
    void trailingNewlineIsRejected() {
        // find() + $ sondaki \n'i geçirirdi; desen tüm metne uygulanmalı.
        assertDeadLetter(generated(n -> data(n).put("summary", "Güzel ürün\n")), ReviewAiTopology.GENERATED_ROUTING_KEY);
    }

    @Test
    void unsafeUnicodeIsRejected() {
        // SafeText: eşi olmayan vekil karakter, U+FFFD/FFFE/FFFF.
        // Eşi olmayan vekil JSON'da kaçış dizisiyle gelir (UTF-8 baytı olarak yazılamaz).
        String loneSurrogate = generated(n -> data(n).put("summary", "Güzel VEKIL ürün")).replace("VEKIL", "\\ud83d");
        assertDeadLetter(loneSurrogate, ReviewAiTopology.GENERATED_ROUTING_KEY);
        assertDeadLetter(generated(n -> data(n).put("summary", "Güzel \uFFFD ürün")), ReviewAiTopology.GENERATED_ROUTING_KEY);
    }

    @Test
    void summaryLengthAndBlankAreChecked() {
        String key = ReviewAiTopology.GENERATED_ROUTING_KEY;
        assertDeadLetter(generated(n -> data(n).put("summary", "")), key);
        assertDeadLetter(generated(n -> data(n).put("summary", "   ")), key);
        assertDeadLetter(generated(n -> data(n).put("summary", "a".repeat(4001))), key);
        assertDeadLetter(generated(n -> data(n).putNull("summary")), key);
        assertDeadLetter(generated(n -> data(n).put("summary", 5)), key);
    }

    @Test
    void basedOnReviewCountAndModelVersionAreChecked() {
        String key = ReviewAiTopology.GENERATED_ROUTING_KEY;
        assertDeadLetter(generated(n -> data(n).put("basedOnReviewCount", 0)), key);
        assertDeadLetter(generated(n -> data(n).put("basedOnReviewCount", 21)), key);
        assertDeadLetter(generated(n -> data(n).put("modelVersion", "")), key);
        assertDeadLetter(generated(n -> data(n).put("modelVersion", "a".repeat(101))), key);
        assertDeadLetter(generated(n -> data(n).put("modelVersion", "model v1")), key);
        assertDeadLetter(generated(n -> data(n).put("modelVersion", "model-v1\n")), key);
        assertDeadLetter(generated(n -> data(n).put("generatedAt", "dün")), key);
    }

    // ------------------------------------------------------------------ hata olayı

    @Test
    void failedFieldsAreStrict() {
        String key = ReviewAiTopology.FAILED_ROUTING_KEY;
        assertDeadLetter(failed(n -> data(n).put("errorCode", "BOOM")), key);
        assertDeadLetter(failed(n -> data(n).put("retryable", "true")), key);
        assertDeadLetter(failed(n -> data(n).remove("retryable")), key);
        assertDeadLetter(failed(n -> data(n).put("modelVersion", "x y")), key);
        ReviewSummaryFailed withModel = (ReviewSummaryFailed) parse(
                failed(n -> data(n).put("modelVersion", "tr-summarizer-2026.11.3")), key);
        assertEquals("tr-summarizer-2026.11.3", withModel.modelVersion());
    }

    @Test
    void errorMessageNeverContainsTheSummary() {
        String secret = "GizliOzetMetni\u202Eabc";
        ReviewAiEventException e = assertThrows(ReviewAiEventException.class, () -> parse(
                generated(n -> data(n).put("summary", secret)), ReviewAiTopology.GENERATED_ROUTING_KEY));
        assertFalse(e.getMessage().contains("GizliOzetMetni"), e.getMessage());
    }

    // ------------------------------------------------------------------ yardımcılar

    private static ReviewAiEvent parse(String body, String routingKey) {
        return ReviewAiEvents.parse(JSON, bytes(body), routingKey, null, null);
    }

    private static void assertDeadLetter(String body, String routingKey) {
        assertDeadLetter(() -> parse(body, routingKey));
    }

    private static void assertDeadLetter(org.junit.jupiter.api.function.Executable call) {
        ReviewAiEventException e = assertThrows(ReviewAiEventException.class, call);
        assertFalse(e.retryable(), "geçersiz mesaj beklemekle düzelmez: DLQ");
    }

    static String generated(Consumer<ObjectNode> change) {
        return example("review-summary-generated.v1.json", change);
    }

    static String failed(Consumer<ObjectNode> change) {
        return example("review-summary-failed.v1.json", change);
    }

    private static String example(String file, Consumer<ObjectNode> change) {
        try {
            ObjectNode node = (ObjectNode) JSON.readTree(Files.readString(EXAMPLES.resolve(file)));
            change.accept(node);
            return JSON.writeValueAsString(node);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static ObjectNode data(ObjectNode node) {
        return (ObjectNode) node.get("data");
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }
}
