-- Konu modeli v8 (sahip isteği 2026-12-25): aynı 43 konu, aynı birleştirme, aynı girdi (ürün adı, metin). Sözün ürüne
-- göre değişen anlamı için 4.728 yorum daha eklendi, Koku konusu eğitimde her ürün türünde geçerli.
-- İki tohum ortalaması, v7 -> v8 eğitimi: aynı söz / farklı ürün 99 denemede 65,5 -> 80,5 doğru; eski 1936 yorumluk
-- testte mikro F1 0.801 -> 0.803; sahibin 200 yorumunda 0.811 -> 0.804, 150 yorumluk sınavda 0.807 -> 0.804.
-- V35'teki gibi: analiz edilmiş her yorum bir kez yeniden istenir; işaret yalnız beklenen model
-- (review-ai.analysis.expected-model) sonucu gelince kalkar. Admin çelişki kararı ve konu düzeltmesi korunur. Silme yok.
-- Sorular için işaret gerekmez: topics_model beklenen sürüm değilse soru yeniden sorulur (QuestionCheckRequester).
UPDATE product_reviews SET analysis_rerun_since = now() WHERE analysis_input IS NOT NULL;
