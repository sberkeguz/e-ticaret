package com.sarikaya.e_ticaret.review.ai;

import java.time.Instant;
import java.util.List;

/**
 * Komutlar (backend → review-ai-service), analiz sözleşmesi v1: contract/review-analysis-requested.v1.schema.json ve
 * contract/review-topic-discovery-requested.v1.schema.json. Kişisel veri yok: yazarın adı, kullanıcı id'si,
 * e-postası taşınmaz; yalnız yorum id'si, puan, metin ve ürün adı.
 */
public final class ReviewAnalysisRequested {
    private ReviewAnalysisRequested() {
    }

    /**
     * Tek yorumun analizi. inputHash = md5(rating || ':' || text) (veritabanı hesaplar); yanıt bu imzayla gelir ve
     * yorum o arada değiştiyse yok sayılır. productName: ürünün adı (konu modeli (ürün adı, metin) çiftiyle çalışır);
     * imzaya girmez, ürün adı değişince yorum yeniden analiz edilmez.
     */
    public record Analyze(String messageId, String type, int version, String occurredAt, Data data) {
        public record Data(long reviewId, long productId, String inputHash, int rating, String text, String productName,
                           String expiresAt) {
        }

        public static Analyze of(String messageId, Instant occurredAt, Data data) {
            return new Analyze(messageId, ReviewAiTopology.ANALYSIS_REQUESTED_TYPE, 1,
                    ReviewSummaryRequested.time(occurredAt), data);
        }
    }

    /**
     * Konu keşfi: hiçbir açık konuya girmeyen yayındaki yorumlar. Servis benzerleri kümeler ve en az
     * minClusterSize yorumluk kümeleri yeni konu olarak önerir (admin onaylamadan görünmez).
     */
    public record Discover(String messageId, String type, int version, String occurredAt, Data data) {
        public record Data(int minClusterSize, List<String> existingTopics, List<Review> reviews) {
        }

        public record Review(long reviewId, String productType, String text) {
        }

        public static Discover of(String messageId, Instant occurredAt, Data data) {
            return new Discover(messageId, ReviewAiTopology.TOPIC_DISCOVERY_REQUESTED_TYPE, 1,
                    ReviewSummaryRequested.time(occurredAt), data);
        }
    }
}
