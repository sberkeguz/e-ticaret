-- Konu modeli v9 ve kötü içerik modeli v2 (sahip isteği 2026-12-28): aynı konular, aynı girdi.
-- v9: eğitime gerçek yemek siparişi yorumları eklendi ("hızlı ve lezzetli" Kargo konusunu kaçırıyordu); sitedeki 179
-- yorumluk sınavda mikro F1 0.862 -> 0.883. kufur-v2: aynı kaynaktan yorumlarla eğitildi; eğitimde olmayan 5.000 temiz
-- yemek yorumunda yanlış alarm 99 -> 20, 50 küfürlü sınav yorumunda yakalama 46 -> 44.
-- V49'daki gibi: analiz edilmiş her yorum bir kez yeniden istenir; işaret yalnız beklenen model
-- (review-ai.analysis.expected-model) sonucu gelince kalkar. Admin kararları ve konu düzeltmesi korunur. Silme yok.
UPDATE product_reviews SET analysis_rerun_since = now() WHERE analysis_input IS NOT NULL;
