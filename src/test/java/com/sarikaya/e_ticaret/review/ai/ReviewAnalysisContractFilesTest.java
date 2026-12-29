package com.sarikaya.e_ticaret.review.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Analiz sözleşmesi (contract/analysis): örnekler şemalara uyar, backend'in ürettiği komutlar şemaya uyar, servisin
 * örnek olaylarını backend okuyucusu kabul eder ve sonuç kimlikleri Python uuid5 ile aynıdır.
 */
class ReviewAnalysisContractFilesTest {
    private static final Path DIR = ReviewAiContractFilesTest.CONTRACT.resolve("analysis");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String COMMAND_ID = "6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10";

    static Stream<String> names() {
        return Stream.of("review-analysis-requested", "review-topic-discovery-requested", "review-analyzed",
                "review-analysis-failed", "review-topics-proposed", "product-type-requested", "product-type-classified",
                "question-check-requested", "question-checked");
    }

    @ParameterizedTest
    @MethodSource("names")
    void ornekSemayaUyar(String name) {
        assertEquals(List.of(), JsonSchemaSubset.validate(schema(name), example(name)));
    }

    @Test
    void backendinKomutlariSemayaUyar() {
        var analyze = ReviewAnalysisRequested.Analyze.of(COMMAND_ID, Instant.parse("2026-12-05T10:15:30.123Z"),
                new ReviewAnalysisRequested.Analyze.Data(42, 16, "5d41402abc4b2a76b9719d911017c592", 5, "Kumaşı ince.",
                        "Erkek Basic Pamuklu Tişört", "2026-12-05T16:15:30.123Z"));
        assertEquals(List.of(), JsonSchemaSubset.validate(schema("review-analysis-requested"), JSON.valueToTree(analyze)));
        var noName = ReviewAnalysisRequested.Analyze.of(COMMAND_ID, Instant.parse("2026-12-05T10:15:30.123Z"),
                new ReviewAnalysisRequested.Analyze.Data(42, 16, "5d41402abc4b2a76b9719d911017c592", 5, "Kumaşı ince.",
                        null, "2026-12-05T16:15:30.123Z"));
        assertEquals(List.of(), JsonSchemaSubset.validate(schema("review-analysis-requested"), JSON.valueToTree(noName)));
        var discover = ReviewAnalysisRequested.Discover.of(COMMAND_ID, Instant.parse("2026-12-05T10:15:30.123Z"),
                new ReviewAnalysisRequested.Discover.Data(50, List.of("Kalite"), List.of(
                        new ReviewAnalysisRequested.Discover.Review(1, null, "a"),
                        new ReviewAnalysisRequested.Discover.Review(2, "Giyim", "b"))));
        assertEquals(List.of(), JsonSchemaSubset.validate(schema("review-topic-discovery-requested"),
                JSON.valueToTree(discover)));
    }

    @Test
    void urunTuruKomutuSemayaUyarVeOrnekOlayiBackendOkur() throws Exception {
        var command = ProductTypeRequested.of(COMMAND_ID, Instant.parse("2026-12-16T03:15:30.123Z"),
                new ProductTypeRequested.Data(16, "Arçelik 3 Kapılı Buzdolabı", "2026-12-16T09:15:30.123Z"));
        assertEquals(List.of(), JsonSchemaSubset.validate(schema("product-type-requested"), JSON.valueToTree(command)));
        byte[] body = java.nio.file.Files.readAllBytes(DIR.resolve("examples/product-type-classified.v1.json"));
        var event = ProductTypeEvents.parse(JSON, body, ReviewAiTopology.PRODUCT_TYPE_CLASSIFIED_ROUTING_KEY, null, null);
        assertEquals("beyaz eşya", event.type());
        assertEquals(16, event.productId());
    }

    @Test
    void soruDenetimiKomutuSemayaUyarVeOrnekOlayiBackendOkur() throws Exception {
        var command = QuestionCheckRequested.of(COMMAND_ID, Instant.parse("2026-12-16T03:15:30.123Z"),
                new QuestionCheckRequested.Data(7, "Bu ürün kaç gramdır, paketi büyük mü?", "Erkek Basic Pamuklu Tişört",
                        "2026-12-16T09:15:30.123Z"));
        assertEquals(List.of(), JsonSchemaSubset.validate(schema("question-check-requested"), JSON.valueToTree(command)));
        byte[] body = java.nio.file.Files.readAllBytes(DIR.resolve("examples/question-checked.v1.json"));
        var event = QuestionCheckEvents.parse(JSON, body, ReviewAiTopology.QUESTION_CHECKED_ROUTING_KEY, null, null);
        assertEquals(7, event.questionId());
        assertFalse(event.offensive());
        assertEquals(List.of("BED"), event.topics());
    }

    @Test
    void servisinOrnekOlaylariniBackendOkur() {
        assertInstanceOf(ReviewAnalysisEvent.Analyzed.class, parse("review-analyzed", "review.analysis.completed"));
        assertInstanceOf(ReviewAnalysisEvent.Failed.class, parse("review-analysis-failed", "review.analysis.failed"));
        var proposed = assertInstanceOf(ReviewAnalysisEvent.TopicsProposed.class,
                parse("review-topics-proposed", "review.topics.proposed"));
        assertFalse(proposed.proposals().isEmpty());
    }

    @Test
    void kotuIcerikAlanlariIstegeBagli() {
        var withScore = assertInstanceOf(ReviewAnalysisEvent.Analyzed.class,
                parse("review-analyzed", "review.analysis.completed"));
        assertEquals(0.0213, withScore.offensiveScore());
        assertFalse(withScore.offensive());

        ObjectNode old = (ObjectNode) example("review-analyzed");
        ((ObjectNode) old.get("data")).remove("offensiveScore");
        ((ObjectNode) old.get("data")).remove("offensive");
        assertEquals(List.of(), JsonSchemaSubset.validate(schema("review-analyzed"), old)); // eski servis sürümü
        var withoutScore = (ReviewAnalysisEvent.Analyzed) ReviewAnalysisEvents.parse(JSON, JSON.writeValueAsBytes(old),
                "review.analysis.completed", null, null);
        assertNull(withoutScore.offensiveScore());
        assertFalse(withoutScore.offensive());

        ObjectNode flagged = (ObjectNode) example("review-analyzed");
        ((ObjectNode) flagged.get("data")).put("offensiveScore", 0.93).put("offensive", true);
        assertTrue(((ReviewAnalysisEvent.Analyzed) ReviewAnalysisEvents.parse(JSON, JSON.writeValueAsBytes(flagged),
                "review.analysis.completed", null, null)).offensive());

        ObjectNode bad = (ObjectNode) example("review-analyzed");
        ((ObjectNode) bad.get("data")).putNull("offensiveScore").put("offensive", true);
        assertThrows(RuntimeException.class, () -> ReviewAnalysisEvents.parse(JSON, JSON.writeValueAsBytes(bad),
                "review.analysis.completed", null, null));
        ((ObjectNode) bad.get("data")).put("offensiveScore", 1.5).put("offensive", false);
        assertThrows(RuntimeException.class, () -> ReviewAnalysisEvents.parse(JSON, JSON.writeValueAsBytes(bad),
                "review.analysis.completed", null, null));
        assertFalse(JsonSchemaSubset.validate(schema("review-analyzed"), bad).isEmpty());
    }

    @Test
    void sonucKimlikleriBelirleyici() {
        assertEquals(uuid5(COMMAND_ID + ":completed"), example("review-analyzed").get("messageId").stringValue());
        assertEquals(uuid5(COMMAND_ID + ":failed"), example("review-analysis-failed").get("messageId").stringValue());
        assertEquals(uuid5(COMMAND_ID + ":proposed"), example("review-topics-proposed").get("messageId").stringValue());
    }

    @Test
    void semaSondakiSatirSonunuReddeder() {
        ObjectNode bad = (ObjectNode) example("review-analyzed");
        ((ObjectNode) bad.get("data")).put("inputHash", "5d41402abc4b2a76b9719d911017c592\n");
        assertFalse(JsonSchemaSubset.validate(schema("review-analyzed"), bad).isEmpty());
    }

    private static ReviewAnalysisEvent parse(String name, String routingKey) {
        byte[] body = JSON.writeValueAsBytes(example(name));
        return ReviewAnalysisEvents.parse(JSON, body, routingKey, null, null);
    }

    private static String uuid5(String name) {
        try {
            var sha1 = java.security.MessageDigest.getInstance("SHA-1");
            UUID ns = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");
            var buf = java.nio.ByteBuffer.allocate(16).putLong(ns.getMostSignificantBits())
                    .putLong(ns.getLeastSignificantBits());
            sha1.update(buf.array());
            byte[] h = sha1.digest(name.getBytes(StandardCharsets.UTF_8));
            h[6] = (byte) ((h[6] & 0x0f) | 0x50);
            h[8] = (byte) ((h[8] & 0x3f) | 0x80);
            var b = java.nio.ByteBuffer.wrap(h, 0, 16);
            return new UUID(b.getLong(), b.getLong()).toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode schema(String name) {
        return read(DIR.resolve(name + ".v1.schema.json"));
    }

    private static JsonNode example(String name) {
        return read(DIR.resolve("examples").resolve(name + ".v1.json"));
    }

    private static JsonNode read(Path file) {
        try {
            return JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
