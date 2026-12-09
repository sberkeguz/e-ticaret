-- 3 yıldızlı yorum kuralı (sahip kararı 2026-12-09): metin çok olumsuz (duygu modeli >= 0.95) ya da çok olumlu
-- (>= 0.90) ise
-- yorum çelişki kuyruğuna düşer. Kural servis tarafında (duygu-v2b-3y), backend'de 3 yıldız artık diğerleriyle aynı.
-- Yalnız analiz edilmiş 3 yıldızlı yorumlar bir kez yeniden istenir; işaret beklenen model
-- (review-ai.analysis.expected-model = duygu-v2b-3y+celiski-v7+konu-v6+kufur-v1) sonucu gelince kalkar.
-- Admin kararı (ADMIN_OK / ADMIN_MISMATCH) korunur. Silme yok.
UPDATE product_reviews SET analysis_rerun_since = now() WHERE rating = 3 AND analysis_input IS NOT NULL;
