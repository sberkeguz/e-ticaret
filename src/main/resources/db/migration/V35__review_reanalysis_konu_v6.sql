-- Konu modeli v6 (sahip onayı 2026-12-07): aynı 43 konu, aynı birleştirme; yalnız daha çok etiketle eğitildi.
-- Aynı 1936 yorumluk testte mikro F1 0.7871 -> 0.7952, makro 0.7858 -> 0.7906 (ai-egitim/kod/gece2/konu_ayni_test.py).
-- V33'teki gibi: analiz edilmiş her yorum bir kez yeniden istenir; işaret yalnız beklenen model
-- (review-ai.analysis.expected-model = duygu-v2b+celiski-v7+konu-v6) sonucu gelince kalkar.
-- Admin çelişki kararı ve admin konu düzeltmesi korunur (ReviewAnalysisHandler). Silme yok.
UPDATE product_reviews SET analysis_rerun_since = now() WHERE analysis_input IS NOT NULL;
