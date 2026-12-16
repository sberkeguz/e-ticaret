package com.sarikaya.e_ticaret.review.ai;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.regex.Pattern;

/**
 * ProductTypeClassified okuyucusu (review-ai-service → backend). Kurallar analiz olaylarıyla aynı: tür routing key
 * ile, AMQP özellikleri gövdeyle çelişmez, sürüm 1, alanlar biçimine uyar. Uymayan mesaj DLQ'ya gider.
 */
public final class ProductTypeEvents {
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern MODEL_VERSION = Pattern.compile("[A-Za-z0-9._:+-]{1,100}");
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{N}](?:[\\p{L}\\p{N} /&'.,-]{0,58}[\\p{L}\\p{N}.])?");
    static final int MAX_NAME = 150;

    /**
     * type: modelin emin olduğu tür etiketi (ör. "beyaz eşya"); model emin değilse null. confidence: en yüksek
     * olasılık.
     */
    public record Classified(String messageId, long productId, String name, String type, double confidence,
                             String modelVersion) {
    }

    private ProductTypeEvents() {
    }

    /** Routing key "review.product-type." ile başlıyorsa; bekleme kuyruğundan dönende gövdedeki türe bakılır. */
    public static boolean isProductTypeMessage(ObjectMapper json, byte[] body, String routingKey) {
        if (routingKey != null && routingKey.startsWith("review.product-type.")) {
            return true;
        }
        if (!ReviewAiTopology.EVENTS_QUEUE.equals(routingKey)) {
            return false;
        }
        try {
            JsonNode root = json.readTree(body);
            JsonNode type = root == null ? null : root.get("type");
            return type != null && type.isString()
                    && ReviewAiTopology.PRODUCT_TYPE_CLASSIFIED_TYPE.equals(type.stringValue());
        } catch (JacksonException unreadable) {
            return false;
        }
    }

    public static Classified parse(ObjectMapper json, byte[] body, String routingKey, String typeProperty,
                                   String messageIdProperty) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (JacksonException unreadable) {
            throw invalid("okunamadı (" + unreadable.getClass().getSimpleName() + ")");
        }
        if (root == null || !root.isObject()) {
            throw invalid("gövdesi JSON nesnesi değil");
        }
        if (!ReviewAiTopology.PRODUCT_TYPE_CLASSIFIED_TYPE.equals(text(root, "type"))) {
            throw invalid("türü (type) bilinmiyor");
        }
        if (!ReviewAiTopology.PRODUCT_TYPE_CLASSIFIED_ROUTING_KEY.equals(routingKey)
                && !ReviewAiTopology.EVENTS_QUEUE.equals(routingKey)) {
            throw invalid("routing key türle eşleşmiyor");
        }
        if (typeProperty != null && !typeProperty.isBlank()
                && !ReviewAiTopology.PRODUCT_TYPE_CLASSIFIED_TYPE.equals(typeProperty)) {
            throw invalid("AMQP type özelliği gövdedeki türle çelişiyor");
        }
        String messageId = text(root, "messageId");
        if (messageId == null || !UUID_TEXT.matcher(messageId).matches()) {
            throw invalid("messageId geçersiz");
        }
        if (messageIdProperty != null && !messageIdProperty.isBlank() && !messageIdProperty.equals(messageId)) {
            throw invalid("AMQP message_id özelliği gövdedeki messageId ile çelişiyor");
        }
        JsonNode version = root.get("version");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() != 1) {
            throw invalid("sürümü (version) 1 değil");
        }
        JsonNode data = root.get("data");
        if (data == null || !data.isObject()) {
            throw invalid("data alanı yok");
        }
        JsonNode id = data.get("productId");
        if (id == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() < 1) {
            throw invalid("productId geçersiz");
        }
        String name = text(data, "name");
        if (name == null || name.isEmpty() || name.length() > MAX_NAME) {
            throw invalid("name geçersiz");
        }
        JsonNode typeNode = data.get("type");
        String type = null;
        if (typeNode != null && !typeNode.isNull()) {
            if (!typeNode.isString() || !LABEL.matcher(typeNode.stringValue()).matches()) {
                throw invalid("type geçersiz");
            }
            type = typeNode.stringValue();
        }
        JsonNode confidence = data.get("confidence");
        if (confidence == null || !confidence.isNumber() || !(confidence.doubleValue() >= 0 && confidence.doubleValue() <= 1)) {
            throw invalid("confidence 0..1 değil");
        }
        String modelVersion = text(data, "modelVersion");
        if (modelVersion == null || !MODEL_VERSION.matcher(modelVersion).matches()) {
            throw invalid("modelVersion geçersiz");
        }
        return new Classified(messageId, id.longValue(), name, type, confidence.doubleValue(), modelVersion);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private static ReviewAiEventException invalid(String reason) {
        return ReviewAiEventException.deadLetter("Ürün türü olayı " + reason);
    }
}
