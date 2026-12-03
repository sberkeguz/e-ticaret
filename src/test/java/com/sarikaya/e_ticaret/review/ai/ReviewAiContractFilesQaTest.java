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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: yorum yapay zekâsı sözleşme dosyalarını ve test doğrulayıcısını (JsonSchemaSubset) kırma denemeleri.
 *
 * Bölümler:
 *  - ACIK_*: bulunan hata (kırmızı); düzeltilince yeşile döner ve kilit testi olarak kalır.
 *  - qa_*: sertlik / kilit testi (yeşil olmalı).
 */
class ReviewAiContractFilesQaTest {
    private static final Path CONTRACT = ReviewAiContractFilesTest.CONTRACT;
    private static final Path SERVICE = Path.of("services", "review-ai-service");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** JsonSchemaSubset'in javadoc'unda "desteklenen" ve "yalnız açıklama" diye sayılanlar. */
    private static final Set<String> SUPPORTED = Set.of("$schema", "$id", "title", "description", "$comment", "examples",
            "type", "const", "enum", "required", "properties", "additionalProperties", "minLength", "maxLength", "pattern",
            "minimum", "maximum", "items", "minItems", "maxItems");

    // ==== ACIK_*: "$" sondaki satır sonundan önce de eşleşir =====================================

    /*
     * JSON Schema "pattern" ECMA-262 ifadesidir: bayraksız "$" yalnız metnin sonunda eşleşir. Java'nın (ve Python
     * re.search'ün) "$"ı ise sondaki tek bir "\n"den ÖNCE de eşleşir. Şemalardaki bütün ^...$ desenleri bu yüzden
     * sonu "\n" olan değeri kabul ediyor: özette satır sonu yasağı, UUID ve modelVersion biçimi delinir.
     */

    @Test
    void ACIK_ozetSonundakiSatirSonuReddedilmeli() {
        assertRejected(ReviewAiContractFilesTest.GENERATED, root -> data(root).put("summary", "Müşteriler memnun.\n"));
    }

    @Test
    void ACIK_modelVersionSonundakiSatirSonuReddedilmeli() {
        assertRejected(ReviewAiContractFilesTest.GENERATED, root -> data(root).put("modelVersion", "tr-summarizer-2026.11.3\n"));
        assertRejected(ReviewAiContractFilesTest.FAILED, root -> data(root).put("modelVersion", "tr-summarizer-2026.11.3\n"));
    }

    @Test
    void ACIK_uuidVeZamanSonundakiSatirSonuReddedilmeli() {
        assertRejected(ReviewAiContractFilesTest.REQUESTED,
                root -> ((ObjectNode) root).put("messageId", root.get("messageId").stringValue() + "\n"));
        assertRejected(ReviewAiContractFilesTest.GENERATED,
                root -> data(root).put("requestId", data(root).get("requestId").stringValue() + "\n"));
        assertRejected(ReviewAiContractFilesTest.REQUESTED,
                root -> data(root).put("expiresAt", "2026-12-02T10:15:30.123Z\n"));
        assertRejected(ReviewAiContractFilesTest.REQUESTED,
                root -> ((ObjectNode) root).put("traceId", "4bf92f3577b34da6a3ce929d0e0e4736\n"));
    }

    // ==== ACIK_*: özet "satır sonu dahil kontrol karakteri yok" diyor, Unicode satır ayırıcıları geçiyor ====

    /** U+2028 LINE SEPARATOR ve U+2029 PARAGRAPH SEPARATOR satır sonudur (Unicode Zl/Zp), desen dışarıda bırakmıyor. */
    @Test
    void ACIK_ozetteUnicodeSatirAyiricisiReddedilmeli() {
        assertRejected(ReviewAiContractFilesTest.GENERATED, root -> data(root).put("summary", "birinci satır ikinci satır"));
        assertRejected(ReviewAiContractFilesTest.GENERATED, root -> data(root).put("summary", "birinci paragraf ikinci"));
    }

    // ==== ACIK_*: doğrulayıcı ziyaret etmediği alt şemadaki bilinmeyen anahtar kelimeyi sessizce geçer ====

    /*
     * JsonSchemaSubset javadoc'u: "tanımadığı her anahtar kelimede doğrulamayı hata ile durdurur. Böylece şemaya
     * buradan denetlenmeyen bir kural sessizce eklenemez". Denetim yalnız örnekte VAR OLAN alanın alt şemasında
     * yapılıyor: isteğe bağlı alan (traceId) yoksa, dizi boşsa ya da ek alan yoksa alt şemadaki "format", "$ref",
     * yanlış yazılmış "maxLenght" vb. hiç görülmez ve doğrulama boş liste (geçerli) döner.
     */

    @Test
    void ACIK_dogrulayici_eksikIstegeBagliAlanin_bilinmeyenAnahtarKelimesindeDurmali() {
        JsonNode schema = JSON.readTree("{\"type\":\"object\",\"properties\":{\"traceId\":{\"type\":\"string\",\"format\":\"uuid\"}}}");
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaSubset.validate(schema, JSON.readTree("{}")));
    }

    @Test
    void ACIK_dogrulayici_bosDizininItemsAltSemasindakiYanlisYazimdaDurmali() {
        JsonNode schema = JSON.readTree("{\"type\":\"array\",\"items\":{\"type\":\"string\",\"maxLenght\":5}}");
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaSubset.validate(schema, JSON.readTree("[]")));
    }

    // ==== qa_*: sertlik / kilit =================================================================

    /** Bugünkü şema dosyalarının TÜM alt şemaları (örnekte bulunmayanlar dahil) yalnız desteklenen anahtar kelimeleri kullanır. */
    @ParameterizedTest
    @MethodSource("com.sarikaya.e_ticaret.review.ai.ReviewAiContractFilesTest#schemaNames")
    void qa_semaDosyasininHerAltSemasiDesteklenenAnahtarKelimelerle(String schemaName) {
        List<String> unsupported = new ArrayList<>();
        walk(read(CONTRACT.resolve(schemaName + ".schema.json")), "", unsupported);
        assertEquals(List.of(), unsupported);
    }

    /** Kişisel veri: her nesne düzeyinde additionalProperties:false; kişi alanı adı şemada geçmez. */
    @Test
    void qa_kisiselVeri_komutunHicbirSeviyesindeSemaDisiAlanYok() {
        // additionalProperties:false her nesne düzeyinde: kök, data, ratingDistribution, reviews[i].
        JsonNode schema = read(CONTRACT.resolve(ReviewAiContractFilesTest.REQUESTED + ".schema.json"));
        assertFalse(schema.get("additionalProperties").booleanValue());
        JsonNode data = schema.get("properties").get("data");
        assertFalse(data.get("additionalProperties").booleanValue());
        assertFalse(data.get("properties").get("ratingDistribution").get("additionalProperties").booleanValue());
        assertFalse(data.get("properties").get("reviews").get("items").get("additionalProperties").booleanValue());
        for (String forbidden : List.of("userId", "userName", "displayName", "email", "author", "customerId", "phone")) {
            assertFalse(schema.toString().contains("\"" + forbidden + "\""), forbidden);
        }
    }

    /** Sınırlar tam değerlerde: 5 ve 20 yorum, 10 ve 2000 karakter (kod noktası) kabul. */
    @Test
    void qa_sinirDegerleriKabulEdilir() {
        String requested = ReviewAiContractFilesTest.REQUESTED;
        assertAccepted(requested, root -> {
            var reviews = (tools.jackson.databind.node.ArrayNode) root.get("data").get("reviews");
            while (reviews.size() > 5) {
                reviews.remove(reviews.size() - 1);
            }
        });
        assertAccepted(requested, root -> review0(root).put("text", "ç".repeat(10)));
        // 2000 kod noktası, 4000 UTF-16 birimi: emoji gibi BMP dışı karakter kod noktasıyla sayılır (Python len()).
        assertAccepted(requested, root -> review0(root).put("text", "🍎".repeat(2000)));
        assertRejected(requested, root -> review0(root).put("text", "🍎".repeat(2001)));
        assertRejected(requested, root -> review0(root).put("text", "ç".repeat(9)));
    }

    /** Bozuk örnek dosyası gerçekten kırmızıya düşer: ornekSemayaUyar her örneği şemayla doğrular (boş liste beklenir). */
    @Test
    void qa_bozukOrnekDogrulamadaHataUretir() {
        JsonNode broken = read(CONTRACT.resolve("examples").resolve(ReviewAiContractFilesTest.REQUESTED + ".json")).deepCopy();
        ((ObjectNode) broken.get("data")).put("language", "en");
        List<String> errors = JsonSchemaSubset.validate(read(CONTRACT.resolve(ReviewAiContractFilesTest.REQUESTED + ".schema.json")), broken);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).startsWith("/data/language"), errors.toString());
    }

    // ==== Dockerfile / .dockerignore ============================================================

    /** Çalışma zamanı kullanıcısı root değil ve CMD'den önce ayarlanır. */
    @Test
    void qa_dockerfileRootOlmayanKullaniciylaCalisir() throws IOException {
        List<String> lines = Files.readAllLines(SERVICE.resolve("Dockerfile"), StandardCharsets.UTF_8).stream()
                .map(String::strip).filter(l -> !l.startsWith("#")).toList();
        List<String> users = lines.stream().filter(l -> l.startsWith("USER ")).toList();
        assertEquals(List.of("USER app"), users);
        int user = lines.indexOf("USER app");
        int cmd = lines.stream().filter(l -> l.startsWith("CMD ")).findFirst().map(lines::indexOf).orElse(-1);
        assertTrue(user >= 0 && cmd > user, "USER, CMD'den önce olmalı");
        assertFalse(lines.stream().anyMatch(l -> l.matches("(?i)^(COPY|ADD)\\s+\\.\\s.*")), "bağlamın tamamı kopyalanmamalı");
        assertFalse(lines.stream().anyMatch(l -> l.startsWith("ADD ")), "ADD (uzak adres/arşiv açma) kullanılmamalı");
    }

    /*
     * .dockerignore kalıpları bağlam köküne göredir: ".env" yalnız ./.env'i dışarıda bırakır. Dockerfile
     * "COPY app ./app" ile app/ altını OLDUĞU GİBİ kopyalar: app/.env, app/config/.env.local, app/secrets/*.pem
     * imaja girer. (Aynı dosyada __pycache__ için "**\/" doğru kullanılmış; .env için kullanılmamış.)
     */
    @Test
    void ACIK_dockerignore_altKlasordekiGizliDosyalariDaDislamali() throws IOException {
        List<String> patterns = Files.readAllLines(SERVICE.resolve(".dockerignore"), StandardCharsets.UTF_8).stream()
                .map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        for (String required : List.of("**/.env", "**/.env.*", "**/*.pem", "**/*.key")) {
            assertTrue(patterns.contains(required), ".dockerignore'da '" + required + "' yok: " + patterns);
        }
    }

    // ==== yardımcılar ===========================================================================

    private static void walk(JsonNode schema, String path, List<String> unsupported) {
        for (String keyword : schema.propertyNames()) {
            if (!SUPPORTED.contains(keyword)) {
                unsupported.add(path + "/" + keyword);
            }
        }
        JsonNode properties = schema.get("properties");
        if (properties != null) {
            for (Map.Entry<String, JsonNode> p : properties.properties()) {
                walk(p.getValue(), path + "/properties/" + p.getKey(), unsupported);
            }
        }
        if (schema.has("items")) {
            walk(schema.get("items"), path + "/items", unsupported);
        }
        if (schema.has("additionalProperties") && schema.get("additionalProperties").isObject()) {
            walk(schema.get("additionalProperties"), path + "/additionalProperties", unsupported);
        }
    }

    private static JsonNode read(Path file) {
        try {
            return JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(file.toString(), e);
        }
    }

    private static JsonNode example(String name) {
        return read(CONTRACT.resolve("examples").resolve(name + ".json"));
    }

    private static ObjectNode data(JsonNode root) {
        return (ObjectNode) root.get("data");
    }

    private static ObjectNode review0(JsonNode root) {
        return (ObjectNode) root.get("data").get("reviews").get(0);
    }

    private static List<String> validateMutated(String schemaName, Consumer<JsonNode> mutation) {
        JsonNode copy = example(schemaName).deepCopy();
        mutation.accept(copy);
        return JsonSchemaSubset.validate(read(CONTRACT.resolve(schemaName + ".schema.json")), copy);
    }

    private static void assertRejected(String schemaName, Consumer<JsonNode> mutation) {
        assertFalse(validateMutated(schemaName, mutation).isEmpty(), "şema kabul etti (" + schemaName + ")");
    }

    private static void assertAccepted(String schemaName, Consumer<JsonNode> mutation) {
        assertEquals(List.of(), validateMutated(schemaName, mutation));
    }
}
