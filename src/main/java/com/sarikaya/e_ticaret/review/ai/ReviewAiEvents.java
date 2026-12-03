package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.shipment.messaging.SafeText;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * review-ai-service olaylarının katı okuyucusu (sözleşme v1). Kurallar:
 * <ul>
 *   <li>Olay türü gövdedeki "type" alanından alınır. Routing key "review.summary." ile başlıyorsa türle
 *       eşleşmelidir (generated ↔ ReviewSummaryGenerated, failed ↔ ReviewSummaryFailed). Bekleme kuyruğundan
 *       dönen mesajın routing key'i ana kuyruğun adıdır ({@link ReviewAiTopology#EVENTS_QUEUE}); o zaman yalnız
 *       gövdedeki tür geçerlidir. Başka her routing key, bilinmeyen tür ya da AMQP "type"/"message_id"
 *       özelliğinin gövdeyle çelişmesi geçersizdir.</li>
 *   <li>Desenler tüm metne uygulanır ({@link java.util.regex.Matcher#matches()}): sondaki "\n" geçmez.</li>
 *   <li>Özet: 1–4000 kod noktası, boş/boşluk değil, kontrol karakteri (U+0000–001F, U+007F–009F), sıfır
 *       genişlikli ve yön işareti (U+061C, U+200B–200F, U+2060–2064, U+FEFF), satır/paragraf ayırıcı (U+2028/2029), yön gömme
 *       (U+202A–202E) ve yön yalıtma (U+2066–2069) içermez; ayrıca {@link SafeText} (eşi olmayan vekil
 *       karakter, U+FFFD–FFFF) kuralına uyar.</li>
 *   <li>Bilinmeyen alanlar yok sayılır.</li>
 * </ul>
 * Geçersiz mesaj beklemekle düzelmez: {@link ReviewAiEventException#deadLetter}. Hata metni yalnız alan adını
 * söyler; gelen değeri (özellikle özet metnini) yazmaz.
 */
public final class ReviewAiEvents {
    public static final int MAX_SUMMARY_CHARS = 4000;
    public static final int MAX_BASED_ON_REVIEW_COUNT = 20;

    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern TIME = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z");
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern MODEL_VERSION = Pattern.compile("[A-Za-z0-9._:+-]{1,100}");
    private static final Pattern SUMMARY = Pattern.compile(
            "[^\\x{0000}-\\x{001F}\\x{007F}-\\x{009F}\\x{061C}\\x{200B}-\\x{200F}\\x{2028}-\\x{202E}\\x{2060}-\\x{2064}\\x{2066}-\\x{2069}\\x{FEFF}]+");

    private ReviewAiEvents() {
    }

    /**
     * @param routingKey        mesajın geldiği routing key (AMQP receivedRoutingKey)
     * @param typeProperty      AMQP "type" özelliği; yoksa null
     * @param messageIdProperty AMQP "message_id" özelliği; yoksa null
     */
    public static ReviewAiEvent parse(ObjectMapper json, byte[] body, String routingKey, String typeProperty,
                                      String messageIdProperty) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (JacksonException unreadable) {
            // Jackson'ın hata metni okuyamadığı sözcüğü tekrarlar (özet sızar): metni de nedeni de taşınmaz.
            throw invalid("okunamadı (" + unreadable.getClass().getSimpleName() + ")");
        }
        if (root == null || !root.isObject()) {
            throw invalid("gövdesi JSON nesnesi değil");
        }
        String type = text(root, "type");
        if (!ReviewAiTopology.GENERATED_TYPE.equals(type) && !ReviewAiTopology.FAILED_TYPE.equals(type)) {
            throw invalid("türü (type) bilinmiyor");
        }
        requireRoutingKeyMatches(routingKey, type);
        if (typeProperty != null && !typeProperty.isBlank() && !typeProperty.equals(type)) {
            throw invalid("AMQP type özelliği gövdedeki türle çelişiyor");
        }
        String messageId = matching(root, "messageId", UUID_TEXT);
        if (messageIdProperty != null && !messageIdProperty.isBlank() && !messageIdProperty.equals(messageId)) {
            throw invalid("AMQP message_id özelliği gövdedeki messageId ile çelişiyor");
        }
        JsonNode version = root.get("version");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() != 1) {
            throw invalid("sürümü (version) 1 değil");
        }
        Instant occurredAt = time(root, "occurredAt");
        String traceId = optionalMatching(root, "traceId", TRACE_ID);

        JsonNode data = root.get("data");
        if (data == null || !data.isObject()) {
            throw invalid("data alanı yok");
        }
        UUID requestId = UUID.fromString(matching(data, "requestId", UUID_TEXT));
        long productId = positiveLong(data, "productId");
        long sourceContentVersion = positiveLong(data, "sourceContentVersion");

        if (ReviewAiTopology.GENERATED_TYPE.equals(type)) {
            String summary = summary(data);
            JsonNode basedOn = data.get("basedOnReviewCount");
            if (basedOn == null || !basedOn.isIntegralNumber() || !basedOn.canConvertToLong()
                    || basedOn.longValue() < 1 || basedOn.longValue() > MAX_BASED_ON_REVIEW_COUNT) {
                throw invalid("basedOnReviewCount 1.." + MAX_BASED_ON_REVIEW_COUNT + " değil");
            }
            String modelVersion = matching(data, "modelVersion", MODEL_VERSION);
            Instant generatedAt = time(data, "generatedAt");
            return new ReviewSummaryGenerated(messageId, occurredAt, traceId, requestId, productId,
                    sourceContentVersion, summary, (int) basedOn.longValue(), modelVersion, generatedAt);
        }
        String errorCode = text(data, "errorCode");
        if (!ReviewSummaryFailed.ERROR_CODES.contains(errorCode)) {
            throw invalid("errorCode bilinmiyor");
        }
        JsonNode retryable = data.get("retryable");
        if (retryable == null || !retryable.isBoolean()) {
            throw invalid("retryable mantıksal değer değil");
        }
        String modelVersion = optionalMatching(data, "modelVersion", MODEL_VERSION);
        return new ReviewSummaryFailed(messageId, occurredAt, traceId, requestId, productId, sourceContentVersion,
                errorCode, retryable.booleanValue(), modelVersion);
    }

    static boolean isUuid(String text) {
        return UUID_TEXT.matcher(text).matches();
    }

    private static void requireRoutingKeyMatches(String routingKey, String type) {
        if (ReviewAiTopology.EVENTS_QUEUE.equals(routingKey)) {
            return; // bekleme kuyruğundan dönüş
        }
        String expected = ReviewAiTopology.GENERATED_TYPE.equals(type)
                ? ReviewAiTopology.GENERATED_ROUTING_KEY : ReviewAiTopology.FAILED_ROUTING_KEY;
        if (!expected.equals(routingKey)) {
            throw invalid("routing key gövdedeki türle eşleşmiyor");
        }
    }

    private static String summary(JsonNode data) {
        JsonNode node = data.get("summary");
        if (node == null || !node.isString()) {
            throw invalid("summary metin değil");
        }
        String summary = node.stringValue();
        int codePoints = summary.codePointCount(0, summary.length());
        if (codePoints < 1 || codePoints > MAX_SUMMARY_CHARS || summary.isBlank()) {
            throw invalid("summary uzunluğu 1.." + MAX_SUMMARY_CHARS + " değil ya da boş");
        }
        if (!SUMMARY.matcher(summary).matches() || !SafeText.isSafe(summary)) {
            throw invalid("summary izin verilmeyen karakter içeriyor");
        }
        return summary;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private static String matching(JsonNode node, String field, Pattern pattern) {
        String value = text(node, field);
        if (value == null || !pattern.matcher(value).matches()) {
            throw invalid(field + " biçimi geçersiz");
        }
        return value;
    }

    /** Alan yoksa ya da null ise null; varsa desene uymalı. */
    private static String optionalMatching(JsonNode node, String field, Pattern pattern) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return matching(node, field, pattern);
    }

    private static Instant time(JsonNode node, String field) {
        String value = matching(node, field, TIME);
        try {
            return Instant.parse(value);
        } catch (DateTimeException notADate) {
            throw invalid(field + " geçerli bir zaman değil");
        }
    }

    private static long positiveLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) {
            throw invalid(field + " pozitif tam sayı değil");
        }
        return value.longValue();
    }

    private static ReviewAiEventException invalid(String reason) {
        return ReviewAiEventException.deadLetter("Yorum yapay zekâsı olayı geçersiz: " + reason + ".");
    }
}
