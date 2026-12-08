-- Kötü içerik modeli kufur-v1 (sahip kararları 2026-12-08): küfür, hakaret, nefret, tehdit, cinsel içerik.
-- Yorum hemen yayına girer; kelime listesinin kaçırdığını model analiz sonucunda incelemeye (IN_REVIEW, sebep
-- AI_OFFENSIVE) çeker. Silme ve otomatik ret yok; admin onayladığı sürüm yeniden çekilmez (ReviewAnalysisHandler).
-- offensive_score: modelin olasılığı (0..1); eski model sonucunda NULL.
-- V33/V35'teki gibi analiz edilmiş her yorum bir kez yeniden istenir; işaret yalnız beklenen model
-- (review-ai.analysis.expected-model = duygu-v2b+celiski-v7+konu-v6+kufur-v1) sonucu gelince kalkar. Böylece yayındaki
-- eski yorumlar da bir kez denetlenir. Silme yok.
ALTER TABLE product_reviews ADD COLUMN offensive_score DOUBLE PRECISION;

UPDATE product_reviews SET analysis_rerun_since = now() WHERE analysis_input IS NOT NULL;
