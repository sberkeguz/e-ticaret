package com.sarikaya.e_ticaret.review.ai;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * QuestionChecked okuyucusu (review-ai-service → backend). Kurallar ürün türü olaylarıyla aynı: tür routing key
 * ile, AMQP özellikleri gövdeyle çelişmez, sürüm 1, alanlar biçimine uyar. Uymayan mesaj DLQ'ya gider.
 */
public final class QuestionCheckEvents {
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern MODEL_VERSION = Pattern.compile("[A-Za-z0-9._:+-]{1,100}");
    private static final Pattern CODE = Pattern.compile("[A-Z0-9-]{1,40}");
    private static final int MAX_TOPICS = 100;

    /** topics: sorunun konu kodları; eski servis sürümü göndermezse null (konulara dokunulmaz). */
    public record Checked(String messageId, long questionId, double offensiveScore, boolean offensive,
                          List<String> topics, String modelVersion) {
    }

    private QuestionCheckEvents() {
    }

    /** Routing key "review.question." ile başlıyorsa; bekleme kuyruğundan dönende gövdedeki türe bakılır. */
    public static boolean isQuestionMessage(ObjectMapper json, byte[] body, String routingKey) {
        if (routingKey != null && routingKey.startsWith("review.question.")) {
            return true;
        }
        if (!ReviewAiTopology.EVENTS_QUEUE.equals(routingKey)) {
            return false;
        }
        try {
            JsonNode root = json.readTree(body);
            JsonNode type = root == null ? null : root.get("type");
            return type != null && type.isString() && ReviewAiTopology.QUESTION_CHECKED_TYPE.equals(type.stringValue());
        } catch (JacksonException unreadable) {
            return false;
        }
    }

    public static Checked parse(ObjectMapper json, byte[] body, String routingKey, String typeProperty,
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
        if (!ReviewAiTopology.QUESTION_CHECKED_TYPE.equals(text(root, "type"))) {
            throw invalid("türü (type) bilinmiyor");
        }
        if (!ReviewAiTopology.QUESTION_CHECKED_ROUTING_KEY.equals(routingKey)
                && !ReviewAiTopology.EVENTS_QUEUE.equals(routingKey)) {
            throw invalid("routing key türle eşleşmiyor");
        }
        if (typeProperty != null && !typeProperty.isBlank()
                && !ReviewAiTopology.QUESTION_CHECKED_TYPE.equals(typeProperty)) {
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
        JsonNode id = data.get("questionId");
        if (id == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() < 1) {
            throw invalid("questionId geçersiz");
        }
        JsonNode score = data.get("offensiveScore");
        if (score == null || !score.isNumber() || !(score.doubleValue() >= 0 && score.doubleValue() <= 1)) {
            throw invalid("offensiveScore 0..1 değil");
        }
        JsonNode offensive = data.get("offensive");
        if (offensive == null || !offensive.isBoolean()) {
            throw invalid("offensive geçersiz");
        }
        String modelVersion = text(data, "modelVersion");
        if (modelVersion == null || !MODEL_VERSION.matcher(modelVersion).matches()) {
            throw invalid("modelVersion geçersiz");
        }
        return new Checked(messageId, id.longValue(), score.doubleValue(), offensive.booleanValue(),
                topics(data.get("topics")), modelVersion);
    }

    private static List<String> topics(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray() || node.size() > MAX_TOPICS) {
            throw invalid("topics dizi değil ya da çok uzun");
        }
        List<String> topics = new ArrayList<>();
        for (JsonNode code : node) {
            if (!code.isString() || !CODE.matcher(code.stringValue()).matches()) {
                throw invalid("topics öğesi konu kodu değil");
            }
            topics.add(code.stringValue());
        }
        if (new HashSet<>(topics).size() != topics.size()) {
            throw invalid("topics tekrar içeriyor");
        }
        return List.copyOf(topics);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private static ReviewAiEventException invalid(String reason) {
        return ReviewAiEventException.deadLetter("Soru denetimi olayı " + reason);
    }
}
