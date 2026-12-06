-- Yeni analiz modeli gelince eski yorumlar bir kez yeniden incelenir (sahip kararı 2026-12-06).
-- analysis_rerun_since: yeniden inceleme istendiği an. ReviewAnalysisRequester bu andan önce istenmiş (ya da hiç
-- istenmemiş) işaretli yorumu metni değişmemiş olsa da gönderir. ReviewAnalysisHandler işareti yalnız beklenen model
-- sürümünün (review-ai.analysis.expected-model) sonucu gelince kaldırır; eski sürüm yanıt verirse işaret kalır ve
-- istek yalnız zaman aşımıyla (6 saat) yinelenir, döngü olmaz.
-- Admin kararları korunur: aynı metin için gelen sonuç ne çelişki kararını (mismatch_state ADMIN_*) ne de admin konu
-- düzeltmesini (topics_fixed_input) ezer. Sonraki model değişikliğinde yeni bir migration aynı sütunu yeniden doldurur.
ALTER TABLE product_reviews ADD COLUMN analysis_rerun_since TIMESTAMPTZ;

UPDATE product_reviews SET analysis_rerun_since = now() WHERE analysis_input IS NOT NULL;
