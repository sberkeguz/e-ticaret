package com.sarikaya.e_ticaret.review.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Yorum yapay zekâsı sözleşme dosyaları (services/review-ai-service/contract/): örnek mesajlar şemalara uyar,
 * şemalar bozuk mesajları reddeder ve örnekler şemaya yazılamayan alanlar arası kurallara uyar.
 *
 * Bu turda backend record'ları (ReviewSummaryRequested / Generated / Failed) yok; onlar gelince örnekler bu
 * record'lara da okunacak ve backend'in ürettiği komut aynı şemayla denetlenecek.
 */
class ReviewAiContractFilesTest {
    static final Path CONTRACT = Path.of("services", "review-ai-service", "contract");
    static final String REQUESTED = "review-summary-requested.v1";
    static final String GENERATED = "review-summary-generated.v1";
    static final String FAILED = "review-summary-failed.v1";
    /** RFC 4122 URL ad alanı (Python uuid.NAMESPACE_URL). */
    static final UUID NAMESPACE_URL = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    static Stream<String> schemaNames() {
        return Stream.of(REQUESTED, GENERATED, FAILED);
    }

    // ---- Dosyalar ve örnekler ----------------------------------------------------------------------

    /** contract/ altında tam olarak bu üç şema var; her örnek bir şemaya ait ve her şemanın örneği var. */
    @Test
    void herOrnekBirSemayaAit_herSemaninOrnegiVar() throws IOException {
        List<String> schemas;
        try (Stream<Path> files = Files.list(CONTRACT)) {
            schemas = files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".schema.json")).sorted().toList();
        }
        assertEquals(schemaNames().map(n -> n + ".schema.json").sorted().toList(), schemas);
        List<String> examples = exampleFiles();
        assertFalse(examples.isEmpty());
        for (String example : examples) {
            assertEquals(1, schemaNames().filter(s -> example.startsWith(s + ".")).count(), example + " hangi şemaya ait?");
        }
        schemaNames().forEach(s -> assertTrue(examples.stream().anyMatch(e -> e.startsWith(s + ".")), s + " örneği yok"));
    }

    @ParameterizedTest
    @MethodSource("exampleFiles")
    void ornekSemayaUyar(String example) {
        String schemaName = schemaNames().filter(s -> example.startsWith(s + ".")).findFirst().orElseThrow();
        assertEquals(List.of(), JsonSchemaSubset.validate(schema(schemaName), read(CONTRACT.resolve("examples").resolve(example))));
    }

    @ParameterizedTest
    @MethodSource("schemaNames")
    void semaTipiVeSurumuSabitler(String schemaName) {
        JsonNode properties = schema(schemaName).get("properties");
        String expectedType = switch (schemaName) {
            case REQUESTED -> "ReviewSummaryRequested";
            case GENERATED -> "ReviewSummaryGenerated";
            default -> "ReviewSummaryFailed";
        };
        assertEquals(expectedType, properties.get("type").get("const").stringValue());
        assertEquals(1, properties.get("version").get("const").intValue());
    }

    // ---- Komut: alanlar arası kurallar (şemaya yazılamayanlar) ------------------------------------

    /** Sahip kararı: reviews = önerilen sıradaki ilk 20 yorum (helpfulCount azalan, eşitlikte en yeni). */
    @Test
    void komutOrnegi_yorumlarOnerilenSirada_ilk20() {
        JsonNode data = example(REQUESTED).get("data");
        JsonNode reviews = data.get("reviews");
        assertEquals(Math.min(20, data.get("totalPublishedTextReviews").intValue()), reviews.size());
        for (int i = 1; i < reviews.size(); i++) {
            JsonNode prev = reviews.get(i - 1);
            JsonNode cur = reviews.get(i);
            int byHelpful = Integer.compare(cur.get("helpfulCount").intValue(), prev.get("helpfulCount").intValue());
            assertTrue(byHelpful < 0 || (byHelpful == 0 && !Instant.parse(cur.get("createdAt").stringValue())
                    .isAfter(Instant.parse(prev.get("createdAt").stringValue()))), "sıra bozuk: " + i);
        }
    }

    /** averageRating ve ratingDistribution bütün yayındaki puanlardandır (metinsizler dahil). */
    @Test
    void komutOrnegi_ortalamaDagilimlaTutarli() {
        JsonNode data = example(REQUESTED).get("data");
        JsonNode distribution = data.get("ratingDistribution");
        long count = 0;
        long sum = 0;
        for (int star = 1; star <= 5; star++) {
            long n = distribution.get(String.valueOf(star)).longValue();
            count += n;
            sum += n * star;
        }
        assertTrue(count >= data.get("totalPublishedTextReviews").longValue(), "metinli yorumlar puanların alt kümesi");
        assertEquals(BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP),
                data.get("averageRating").decimalValue().setScale(2, RoundingMode.HALF_UP));
        for (JsonNode review : data.get("reviews")) {
            assertTrue(distribution.get(review.get("rating").asString()).intValue() > 0);
        }
    }

    // ---- Sonuçlar: komutla bağı ------------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("resultNames")
    void sonucOrnegi_komutaBagli_messageIdBelirleyici(String schemaName, String suffix) {
        JsonNode command = example(REQUESTED);
        JsonNode result = example(schemaName);
        String requestId = command.get("messageId").stringValue();
        assertEquals(requestId, result.get("data").get("requestId").stringValue());
        assertEquals(command.get("data").get("productId"), result.get("data").get("productId"));
        assertEquals(command.get("data").get("contentVersion"), result.get("data").get("sourceContentVersion"));
        assertEquals(uuid5(NAMESPACE_URL, requestId + suffix).toString(), result.get("messageId").stringValue(),
                "sonuç messageId = uuid5(NAMESPACE_URL, requestId + \"" + suffix + "\")");
    }

    static Stream<org.junit.jupiter.params.provider.Arguments> resultNames() {
        return Stream.of(org.junit.jupiter.params.provider.Arguments.of(GENERATED, ":generated"),
                org.junit.jupiter.params.provider.Arguments.of(FAILED, ":failed"));
    }

    @Test
    void ozetOrnegi_sinirlarKomutaGore() {
        JsonNode command = example(REQUESTED).get("data");
        JsonNode data = example(GENERATED).get("data");
        String summary = data.get("summary").stringValue();
        assertTrue(summary.codePointCount(0, summary.length()) <= command.get("maxSummaryChars").intValue());
        assertTrue(data.get("basedOnReviewCount").intValue() <= command.get("reviews").size(),
                "basedOnReviewCount modele giden yorum sayısını geçemez");
    }

    /** Beklenen değer Python ile hesaplandı: uuid.uuid5(uuid.NAMESPACE_URL, "https://example.com/"). */
    @Test
    void uuid5BilinenDegerleUyar() {
        assertEquals("dd2c1780-811a-5296-81c5-178a0ef488bc", uuid5(NAMESPACE_URL, "https://example.com/").toString());
    }

    // ---- Şemalar bozuk mesajı reddeder (her biri tek bir kuralı dener) --------------------------

    @Test
    void komut_21YorumReddedilir() {
        assertRejected(REQUESTED, root -> {
            ArrayNode reviews = (ArrayNode) root.get("data").get("reviews");
            reviews.add(reviews.get(0).deepCopy());
        });
    }

    @Test
    void komut_4YorumReddedilir() {
        assertRejected(REQUESTED, root -> {
            ArrayNode reviews = (ArrayNode) root.get("data").get("reviews");
            while (reviews.size() > 4) {
                reviews.remove(reviews.size() - 1);
            }
        });
    }

    @Test
    void komut_puanDagilimiEksikseReddedilir() {
        assertRejected(REQUESTED, root -> ((ObjectNode) root.get("data")).remove("ratingDistribution"));
        assertRejected(REQUESTED, root -> ((ObjectNode) root.get("data").get("ratingDistribution")).remove("3"));
        assertRejected(REQUESTED, root -> ((ObjectNode) root.get("data").get("ratingDistribution")).put("6", 1));
        assertRejected(REQUESTED, root -> ((ObjectNode) root.get("data").get("ratingDistribution")).put("2", -1));
    }

    /** Mesajda kişisel veri yok: isim, kullanıcı id'si, e-posta alanı şemaya uymaz. */
    @Test
    void komut_kisiselVeriAlaniReddedilir() {
        assertRejected(REQUESTED, root -> review0(root).put("displayName", "Ayşe Y."));
        assertRejected(REQUESTED, root -> review0(root).put("userId", 7));
        assertRejected(REQUESTED, root -> ((ObjectNode) root.get("data")).put("email", "a@b.c"));
        assertRejected(REQUESTED, root -> ((ObjectNode) root).put("userId", 7));
    }

    @Test
    void komut_yorumKurallari() {
        assertRejected(REQUESTED, root -> review0(root).put("rating", 6));
        assertRejected(REQUESTED, root -> review0(root).put("rating", 0));
        assertRejected(REQUESTED, root -> review0(root).put("rating", 4.5));
        assertRejected(REQUESTED, root -> review0(root).put("text", "kısa yazı"));
        assertRejected(REQUESTED, root -> review0(root).put("text", "a".repeat(2001)));
        assertRejected(REQUESTED, root -> review0(root).remove("text"));
        assertRejected(REQUESTED, root -> review0(root).put("helpfulCount", -1));
        assertRejected(REQUESTED, root -> review0(root).put("createdAt", "2026-11-20 08:01:12"));
        assertRejected(REQUESTED, root -> review0(root).put("createdAt", "2026-11-20T08:01:12+03:00"));
    }

    @Test
    void komut_zarfVeVeriKurallari() {
        assertRejected(REQUESTED, root -> ((ObjectNode) root).put("version", 2));
        assertRejected(REQUESTED, root -> ((ObjectNode) root).put("type", "ReviewSummaryGenerated"));
        assertRejected(REQUESTED, root -> ((ObjectNode) root).put("messageId", "6F1C2A9E-3B7D-4C1E-9A55-0D2F7B8E4C10"));
        assertRejected(REQUESTED, root -> ((ObjectNode) root).remove("occurredAt"));
        assertRejected(REQUESTED, root -> ((ObjectNode) root).put("traceId", "abc"));
        assertRejected(REQUESTED, root -> data(root).put("language", "en"));
        assertRejected(REQUESTED, root -> data(root).put("totalPublishedTextReviews", 4));
        assertRejected(REQUESTED, root -> data(root).put("maxSummaryChars", 4001));
        assertRejected(REQUESTED, root -> data(root).put("averageRating", 5.01));
        assertRejected(REQUESTED, root -> data(root).put("productId", 0));
        assertRejected(REQUESTED, root -> data(root).remove("expiresAt"));
    }

    /** traceId isteğe bağlıdır (zamanlanmış işte iz olmayabilir). */
    @Test
    void komut_traceIdOlmadanGecerli() {
        ObjectNode root = (ObjectNode) example(REQUESTED).deepCopy();
        root.remove("traceId");
        assertEquals(List.of(), JsonSchemaSubset.validate(schema(REQUESTED), root));
    }

    @Test
    void ozet_kurallari() {
        assertRejected(GENERATED, root -> data(root).put("summary", ""));
        assertRejected(GENERATED, root -> data(root).put("summary", "a".repeat(4001)));
        assertRejected(GENERATED, root -> data(root).put("summary", "satır\nsonu"));
        assertRejected(GENERATED, root -> data(root).put("summary", "sekme\tvar"));
        assertRejected(GENERATED, root -> data(root).put("summary", "gizli\u0085karakter"));
        assertRejected(GENERATED, root -> data(root).put("basedOnReviewCount", 0));
        assertRejected(GENERATED, root -> data(root).put("basedOnReviewCount", 21));
        assertRejected(GENERATED, root -> data(root).put("modelVersion", "tr summarizer"));
        assertRejected(GENERATED, root -> data(root).put("modelVersion", "a".repeat(101)));
        assertRejected(GENERATED, root -> data(root).remove("sourceContentVersion"));
        assertRejected(GENERATED, root -> data(root).put("reviews", "metin geri gönderilmez"));
    }

    @Test
    void hata_kurallari() {
        assertRejected(FAILED, root -> data(root).put("errorCode", "TIMEOUT"));
        assertRejected(FAILED, root -> data(root).put("errorMessage", "yorum metni sızabilir"));
        assertRejected(FAILED, root -> data(root).remove("retryable"));
        assertRejected(FAILED, root -> data(root).put("modelVersion", "boşluklu ad"));
        ObjectNode withModel = (ObjectNode) example(FAILED).deepCopy();
        data(withModel).put("modelVersion", "tr-summarizer-2026.11.3");
        assertEquals(List.of(), JsonSchemaSubset.validate(schema(FAILED), withModel));
    }

    /**
     * Müşteriye gösterilen özet: yön denetimi (RTL/LTR gömme ve yalıtma: U+202A-202E, U+2066-2069) ve sıfır
     * genişlikli karakterler (U+200B-200F, U+FEFF) metni görünmeden değiştirir; Unicode satır/paragraf ayırıcıları
     * (U+2028/2029) satır sonudur. Hepsi reddedilir, sıradan Türkçe metin ve noktalama kabul edilir.
     */
    @Test
    void ozet_gorunmezVeYonKarakterleriReddedilir() {
        int[] forbidden = {0x061C, 0x2060, 0x2061, 0x2062, 0x2063, 0x2064, 0x200B, 0x200C, 0x200D, 0x200E, 0x200F, 0x2028, 0x2029,
                0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069, 0xFEFF};
        for (int cp : forbidden) {
            String summary = "Müşteriler" + Character.toString(cp) + " memnun.";
            assertRejected(GENERATED, root -> data(root).put("summary", summary));
        }
        // Sınırların hemen dışı ve olağan noktalama geçer.
        for (String ok : List.of("Fiyat‐kalite dengesi iyi.", "“Taze” geldi — teşekkürler…", "a‰b", "a⁥b")) {
            ObjectNode root = (ObjectNode) example(GENERATED).deepCopy();
            data(root).put("summary", ok);
            assertEquals(List.of(), JsonSchemaSubset.validate(schema(GENERATED), root), ok);
        }
    }

    /** Desendeki "$" ECMA-262 gibi yalnız metin sonudur; karakter sınıfındaki ya da kaçırılmış "$" düz karakterdir. */
    @Test
    void dogrulayiciDesenSonuEcmaGibi() throws Exception {
        JsonNode anchored = JSON.readTree("{\"type\":\"string\",\"pattern\":\"^ab$\"}");
        assertEquals(List.of(), JsonSchemaSubset.validate(anchored, JSON.readTree("\"ab\"")));
        assertFalse(JsonSchemaSubset.validate(anchored, JSON.readTree("\"ab\\n\"")).isEmpty());
        assertFalse(JsonSchemaSubset.validate(anchored, JSON.readTree("\"ab\\r\\n\"")).isEmpty());

        JsonNode literalDollar = JSON.readTree("{\"type\":\"string\",\"pattern\":\"^[$]\\\\$$\"}");
        assertEquals(List.of(), JsonSchemaSubset.validate(literalDollar, JSON.readTree("\"$$\"")));
        assertFalse(JsonSchemaSubset.validate(literalDollar, JSON.readTree("\"$$\\n\"")).isEmpty());

        // Bağlanmamış desen ECMA gibi her yerde arar.
        JsonNode unanchored = JSON.readTree("{\"type\":\"string\",\"pattern\":\"b\"}");
        assertEquals(List.of(), JsonSchemaSubset.validate(unanchored, JSON.readTree("\"abc\"")));
    }

    /** Doğrulayıcı tanımadığı anahtar kelimeyi sessizce geçmez. */
    @Test
    void dogrulayiciBilinmeyenAnahtarKelimedeDurur() {
        JsonNode schema = JSON.readTree("{\"type\":\"string\",\"format\":\"date-time\"}");
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaSubset.validate(schema, JSON.readTree("\"x\"")));
        // Örnekte olmayan alanın alt şemasındaki yanlış tür adı ya da ek alan şemasındaki bilinmeyen kelime de durdurur.
        JsonNode typo = JSON.readTree("{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"strng\"}}}");
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaSubset.validate(typo, JSON.readTree("{}")));
        JsonNode additional = JSON.readTree("{\"type\":\"object\",\"additionalProperties\":{\"$ref\":\"#/x\"}}");
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaSubset.validate(additional, JSON.readTree("{}")));
    }

    // ---- Yardımcılar -----------------------------------------------------------------------------

    static List<String> exampleFiles() throws IOException {
        try (Stream<Path> files = Files.list(CONTRACT.resolve("examples"))) {
            return files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".json")).sorted().toList();
        }
    }

    private static JsonNode schema(String name) {
        return read(CONTRACT.resolve(name + ".schema.json"));
    }

    private static JsonNode example(String name) {
        return read(CONTRACT.resolve("examples").resolve(name + ".json"));
    }

    private static JsonNode read(Path file) {
        try {
            return JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(file.toString(), e);
        }
    }

    private static ObjectNode data(JsonNode root) {
        return (ObjectNode) root.get("data");
    }

    private static ObjectNode review0(JsonNode root) {
        return (ObjectNode) root.get("data").get("reviews").get(0);
    }

    private static void assertRejected(String schemaName, Consumer<JsonNode> mutation) {
        JsonNode copy = example(schemaName).deepCopy();
        mutation.accept(copy);
        assertFalse(JsonSchemaSubset.validate(schema(schemaName), copy).isEmpty(), "şema kabul etti: " + copy);
    }

    /** RFC 4122 sürüm 5 (SHA-1, ad tabanlı) UUID; Python uuid.uuid5 ile aynı. */
    static UUID uuid5(UUID namespace, String name) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            ByteBuffer ns = ByteBuffer.allocate(16);
            ns.putLong(namespace.getMostSignificantBits()).putLong(namespace.getLeastSignificantBits());
            sha1.update(ns.array());
            sha1.update(name.getBytes(StandardCharsets.UTF_8));
            byte[] hash = sha1.digest();
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
            ByteBuffer bytes = ByteBuffer.wrap(hash, 0, 16);
            return new UUID(bytes.getLong(), bytes.getLong());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
