package com.sarikaya.e_ticaret.review.ai;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Analiz olaylarının katı okuyucusu (analiz sözleşmesi v1). Özet olaylarının kurallarıyla aynı mantık:
 * routing key türle eşleşmeli (bekleme kuyruğundan dönen mesajda routing key ana kuyruğun adıdır, o zaman gövdedeki
 * tür geçerlidir), AMQP type / message_id gövdeyle çelişmemeli, sürüm 1. Bilinmeyen alanlar yok sayılır.
 * Geçersiz mesaj beklemekle düzelmez: {@link ReviewAiEventException#deadLetter}. Hata metni gelen değeri yazmaz.
 */
public final class ReviewAnalysisEvents {
    public static final int MAX_TOPICS = 30;
    public static final int MAX_PROPOSALS = 20;
    public static final int MAX_PROPOSAL_REVIEWS = 5000;

    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern MD5 = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern CODE = Pattern.compile("[A-Z0-9-]{1,40}");
    private static final Pattern MODEL_VERSION = Pattern.compile("[A-Za-z0-9._:+-]{1,100}");
    private static final Pattern REASON = Pattern.compile("[a-z_]{1,40}");
    /** Konu adı, anahtar sözcük, ürün türü: harf, rakam, boşluk ve birkaç işaret; baştaki/sondaki boşluk yok. */
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{N}](?:[\\p{L}\\p{N} /&'.,-]{0,58}[\\p{L}\\p{N}.])?");

    private static final Map<String, String> ROUTING_KEY_BY_TYPE = Map.of(
            ReviewAiTopology.ANALYZED_TYPE, ReviewAiTopology.ANALYZED_ROUTING_KEY,
            ReviewAiTopology.ANALYSIS_FAILED_TYPE, ReviewAiTopology.ANALYSIS_FAILED_ROUTING_KEY,
            ReviewAiTopology.TOPICS_PROPOSED_TYPE, ReviewAiTopology.TOPICS_PROPOSED_ROUTING_KEY);

    private ReviewAnalysisEvents() {
    }

    /**
     * Mesaj analiz olayı mı (yoksa özet olayı mı)? Routing key "review.analysis." / "review.topics." ile başlıyorsa
     * evet. Bekleme kuyruğundan dönen mesajda (routing key = ana kuyruk adı) gövdedeki türe bakılır; gövde
     * okunamıyorsa hayır (özet okuyucusu reddeder).
     */
    public static boolean isAnalysisMessage(ObjectMapper json, byte[] body, String routingKey) {
        if (routingKey != null && (routingKey.startsWith("review.analysis.") || routingKey.startsWith("review.topics."))) {
            return true;
        }
        if (!ReviewAiTopology.EVENTS_QUEUE.equals(routingKey)) {
            return false;
        }
        try {
            JsonNode root = json.readTree(body);
            JsonNode type = root == null ? null : root.get("type");
            return type != null && type.isString() && ROUTING_KEY_BY_TYPE.containsKey(type.stringValue());
        } catch (JacksonException unreadable) {
            return false;
        }
    }

    public static ReviewAnalysisEvent parse(ObjectMapper json, byte[] body, String routingKey, String typeProperty,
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
        String type = string(root, "type");
        String expectedKey = type == null ? null : ROUTING_KEY_BY_TYPE.get(type);
        if (expectedKey == null) {
            throw invalid("türü (type) bilinmiyor");
        }
        if (!expectedKey.equals(routingKey) && !ReviewAiTopology.EVENTS_QUEUE.equals(routingKey)) {
            throw invalid("routing key türle eşleşmiyor");
        }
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
        JsonNode data = root.get("data");
        if (data == null || !data.isObject()) {
            throw invalid("data alanı yok");
        }
        return switch (type) {
            case ReviewAiTopology.ANALYZED_TYPE -> analyzed(messageId, data);
            case ReviewAiTopology.ANALYSIS_FAILED_TYPE -> new ReviewAnalysisEvent.Failed(messageId,
                    positiveLong(data, "reviewId"), matching(data, "inputHash", MD5), matching(data, "reason", REASON));
            default -> proposed(messageId, data);
        };
    }

    private static ReviewAnalysisEvent.Analyzed analyzed(String messageId, JsonNode data) {
        long reviewId = positiveLong(data, "reviewId");
        String inputHash = matching(data, "inputHash", MD5);
        JsonNode sentiment = data.get("sentimentPositive");
        Double sentimentPositive = sentiment == null || sentiment.isNull() ? null : probability(data, "sentimentPositive");
        boolean sentimentMismatch = bool(data, "sentimentMismatch");
        if (sentimentPositive == null && sentimentMismatch) {
            throw invalid("duygu puanı yokken sentimentMismatch true");
        }
        double mismatchScore = probability(data, "mismatchScore");
        boolean modelMismatch = bool(data, "modelMismatch");
        List<String> topics = new ArrayList<>();
        for (JsonNode code : array(data, "topics", 0, MAX_TOPICS)) {
            if (!code.isString() || !CODE.matcher(code.stringValue()).matches()) {
                throw invalid("topics öğesi konu kodu değil");
            }
            topics.add(code.stringValue());
        }
        if (new HashSet<>(topics).size() != topics.size()) {
            throw invalid("topics tekrar içeriyor");
        }
        // Kötü içerik alanları isteğe bağlı (eski servis sürümü göndermez); ikisi birlikte gelir.
        JsonNode offensiveNode = data.get("offensiveScore");
        Double offensiveScore = offensiveNode == null || offensiveNode.isNull() ? null : probability(data, "offensiveScore");
        boolean offensive = data.has("offensive") && !data.get("offensive").isNull() && bool(data, "offensive");
        if (offensiveScore == null && offensive) {
            throw invalid("kötü içerik puanı yokken offensive true");
        }
        return new ReviewAnalysisEvent.Analyzed(messageId, reviewId, inputHash, sentimentPositive, sentimentMismatch,
                mismatchScore, modelMismatch, List.copyOf(topics), matching(data, "modelVersion", MODEL_VERSION),
                offensiveScore, offensive);
    }

    private static ReviewAnalysisEvent.TopicsProposed proposed(String messageId, JsonNode data) {
        List<ReviewAnalysisEvent.Proposal> proposals = new ArrayList<>();
        for (JsonNode p : array(data, "proposals", 1, MAX_PROPOSALS)) {
            if (!p.isObject()) {
                throw invalid("proposals öğesi nesne değil");
            }
            String name = matching(p, "name", LABEL);
            List<Long> reviewIds = new ArrayList<>();
            Set<Long> seen = new HashSet<>();
            for (JsonNode id : array(p, "reviewIds", 1, MAX_PROPOSAL_REVIEWS)) {
                if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() < 1 || !seen.add(id.longValue())) {
                    throw invalid("reviewIds öğesi geçersiz ya da tekrar");
                }
                reviewIds.add(id.longValue());
            }
            proposals.add(new ReviewAnalysisEvent.Proposal(name, labels(p, "keywords"), labels(p, "productTypes"),
                    List.copyOf(reviewIds)));
        }
        return new ReviewAnalysisEvent.TopicsProposed(messageId, List.copyOf(proposals));
    }

    private static List<String> labels(JsonNode node, String field) {
        List<String> out = new ArrayList<>();
        for (JsonNode v : array(node, field, 0, 10)) {
            if (!v.isString() || !LABEL.matcher(v.stringValue()).matches()) {
                throw invalid(field + " öğesi geçersiz");
            }
            out.add(v.stringValue());
        }
        return List.copyOf(out);
    }

    private static Iterable<JsonNode> array(JsonNode node, String field, int min, int max) {
        JsonNode v = node.get(field);
        if (v == null || !v.isArray() || v.size() < min || v.size() > max) {
            throw invalid(field + " " + min + ".." + max + " öğeli dizi değil");
        }
        return v;
    }

    private static String string(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isString() ? v.stringValue() : null;
    }

    private static String matching(JsonNode node, String field, Pattern pattern) {
        String v = string(node, field);
        if (v == null || !pattern.matcher(v).matches()) {
            throw invalid(field + " alanı geçersiz");
        }
        return v;
    }

    private static boolean bool(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || !v.isBoolean()) {
            throw invalid(field + " true/false değil");
        }
        return v.booleanValue();
    }

    private static double probability(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || !v.isNumber() || !Double.isFinite(v.doubleValue()) || v.doubleValue() < 0 || v.doubleValue() > 1) {
            throw invalid(field + " 0..1 arası sayı değil");
        }
        return v.doubleValue();
    }

    private static long positiveLong(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong() || v.longValue() < 1) {
            throw invalid(field + " pozitif tamsayı değil");
        }
        return v.longValue();
    }

    private static ReviewAiEventException invalid(String reason) {
        return ReviewAiEventException.deadLetter("Yorum analizi olayı geçersiz: " + reason);
    }
}
