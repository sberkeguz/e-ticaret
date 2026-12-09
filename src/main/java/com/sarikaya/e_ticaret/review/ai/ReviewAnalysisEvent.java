package com.sarikaya.e_ticaret.review.ai;

import java.util.List;

/** review-ai-service'ten gelen, doğrulanmış analiz olayı ({@link ReviewAnalysisEvents#parse} üretir). */
public sealed interface ReviewAnalysisEvent {
    String messageId();

    /**
     * Yorumun analizi. sentimentPositive duygu modelinin "olumlu" olasılığı (eski servis 3 yıldızda null gönderir).
     * sentimentMismatch: duygu modeline göre çelişki (1-2 yıldıza olumlu, 4-5 yıldıza olumsuz, 3 yıldıza çok olumsuz ya da
     * çok olumlu metin).
     * modelMismatch: çelişki modelinin kararı (servis kendi eşiğiyle verir). topics: konu kodları.
     * offensiveScore: kötü içerik (küfür, hakaret, nefret, tehdit, cinsel) modelinin olasılığı; offensive: servisin
     * kendi eşiğiyle kararı. Kötü içerik modeli olmayan eski servis sürümü göndermez: null / false.
     */
    record Analyzed(String messageId, long reviewId, String inputHash, Double sentimentPositive,
                    boolean sentimentMismatch, double mismatchScore, boolean modelMismatch, List<String> topics,
                    String modelVersion, Double offensiveScore, boolean offensive) implements ReviewAnalysisEvent {
    }

    /** Analiz kalıcı olarak yapılamadı (ör. metin okunamadı). İstek süresi dolunca yeniden gönderilir. */
    record Failed(String messageId, long reviewId, String inputHash, String reason) implements ReviewAnalysisEvent {
    }

    /** Yeni konu önerileri. */
    record TopicsProposed(String messageId, List<Proposal> proposals) implements ReviewAnalysisEvent {
    }

    record Proposal(String name, List<String> keywords, List<String> productTypes, List<Long> reviewIds) {
    }
}
