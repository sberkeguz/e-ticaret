package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.payment.events.RetryRoute;

/**
 * Yorum yapay zekâsı mesajlaşmasının (sözleşme v1, services/review-ai-service/README.md) adları.
 *
 * Topoloji sahibi docker/rabbitmq/init-review-ai-user.sh'dir; backend hiçbir şey tanımlamaz. Bu adlar bilerek
 * {@link com.sarikaya.e_ticaret.messaging.BrokerTopology}'de YOKTUR: yorum yapay zekâsı kritik değildir. Nesneler
 * eksikse yalnızca özet üretilmez; ödeme "kapalı" görünmez, açılış durmaz, ödeme ve kargo dinleyicileri çalışır
 * (dinleyici kuyruk yokken missing-queues-fatal=false ile bekler, yayın hatası istek işaretini değiştirmez).
 */
public final class ReviewAiTopology {
    public static final String EXCHANGE = "reviews";

    /** Komut (backend → review-ai-service). */
    public static final String SUMMARY_REQUEST_ROUTING_KEY = "commands.review-summary.generate";

    /** Olaylar (review-ai-service → backend): "review.summary.#" → backend'in kendi kuyruğu. */
    public static final String EVENTS_QUEUE = "backend.review-ai-events";
    public static final RetryRoute EVENTS_ROUTE = new RetryRoute(EVENTS_QUEUE);
    public static final String EVENT_ROUTING_KEY_PREFIX = "review.summary.";
    public static final String GENERATED_ROUTING_KEY = "review.summary.generated";
    public static final String FAILED_ROUTING_KEY = "review.summary.failed";

    public static final String REQUESTED_TYPE = "ReviewSummaryRequested";
    public static final String GENERATED_TYPE = "ReviewSummaryGenerated";
    public static final String FAILED_TYPE = "ReviewSummaryFailed";

    /** Yorum analizi (çelişki + konu) komutu ve konu keşfi komutu (backend → review-ai-service). */
    public static final String ANALYSIS_REQUEST_ROUTING_KEY = "commands.review-analysis.analyze";
    public static final String TOPIC_DISCOVERY_ROUTING_KEY = "commands.review-topics.discover";
    public static final String ANALYSIS_REQUESTED_TYPE = "ReviewAnalysisRequested";
    public static final String TOPIC_DISCOVERY_REQUESTED_TYPE = "ReviewTopicDiscoveryRequested";

    /** Analiz olayları da backend.review-ai-events'e gelir ("review.analysis.#", "review.topics.#"). */
    public static final String ANALYZED_ROUTING_KEY = "review.analysis.completed";
    public static final String ANALYSIS_FAILED_ROUTING_KEY = "review.analysis.failed";
    public static final String TOPICS_PROPOSED_ROUTING_KEY = "review.topics.proposed";
    public static final String ANALYZED_TYPE = "ReviewAnalyzed";
    public static final String ANALYSIS_FAILED_TYPE = "ReviewAnalysisFailed";
    public static final String TOPICS_PROPOSED_TYPE = "ReviewTopicsProposed";

    /**
     * Ürün türü (adım 15): ürün adından tür tahmini. Komut analiz kuyruğuna gider (aynı model süreci), sonuç
     * backend.review-ai-events'e "review.product-type.#" ile gelir.
     */
    public static final String PRODUCT_TYPE_REQUEST_ROUTING_KEY = "commands.product-type.classify";
    public static final String PRODUCT_TYPE_REQUESTED_TYPE = "ProductTypeRequested";
    public static final String PRODUCT_TYPE_CLASSIFIED_ROUTING_KEY = "review.product-type.classified";
    public static final String PRODUCT_TYPE_CLASSIFIED_TYPE = "ProductTypeClassified";

    /**
     * Soru denetimi: ürün sorusu yalnız küfür modeline sorulur. Komut analiz kuyruğuna gider, sonuç
     * backend.review-ai-events'e "review.question.#" ile gelir. Sonuçta soru metni yoktur.
     */
    public static final String QUESTION_CHECK_ROUTING_KEY = "commands.question.check";
    public static final String QUESTION_CHECK_TYPE = "QuestionCheckRequested";
    public static final String QUESTION_CHECKED_ROUTING_KEY = "review.question.checked";
    public static final String QUESTION_CHECKED_TYPE = "QuestionChecked";

    /**
     * Servis aç/kapat ({@link ReviewAiPower}; backend hep "açık" ister, panel düğmesi yalnız özet): istenen durum (backend → servis) ve servisin bildirdiği durum. Durum
     * ayrı kuyruktadır: birkaç saniyede bir yinelenen bildirim, sınırlı olay kuyruğundaki sonuçları dışarı itmesin.
     */
    public static final String POWER_ROUTING_KEY = "commands.review-ai.power";
    public static final String POWER_REQUESTED_TYPE = "ReviewAiPowerRequested";
    public static final String STATUS_QUEUE = "backend.review-ai-status";
    public static final String STATUS_REPORTED_TYPE = "ReviewAiStatusReported";

    private ReviewAiTopology() {
    }
}
