-- Konu modeli v7 (sahip onayı 2026-12-24): aynı 43 konu, aynı birleştirme. Girdi (ürün adı, metin) çifti; öğretmen
-- verisiyle 21.340 yorumla eğitildi. Aynı 1936 yorumluk testte mikro F1 0.7905 -> 0.8007; 150 yorumluk sınavda
-- 0.765 -> 0.820 (ai-egitim/sahip300/gece3_sonuc.json, sahip150/puan.json).
-- V35'teki gibi: analiz edilmiş her yorum bir kez yeniden istenir; işaret yalnız beklenen model
-- (review-ai.analysis.expected-model) sonucu gelince kalkar. Admin çelişki kararı ve konu düzeltmesi korunur. Silme yok.
UPDATE product_reviews SET analysis_rerun_since = now() WHERE analysis_input IS NOT NULL;

-- Soru konuları (sahip isteği 2026-12-24: müşteri soruları konuya göre süzebilsin). Konuları yapay zekâ verir;
-- yorumlarla aynı konu listesi (review_topics). topics_model: konuları veren model sürümü; beklenen sürüm değilse
-- (yeni soru, eski soru ya da yeni model) soru yeniden sorulur (QuestionCheckRequester).
CREATE TABLE product_question_topics (
    question_id BIGINT NOT NULL REFERENCES product_questions (id) ON DELETE CASCADE,
    topic_id    BIGINT NOT NULL REFERENCES review_topics (id),
    PRIMARY KEY (question_id, topic_id)
);

CREATE INDEX ix_product_question_topics_topic ON product_question_topics (topic_id, question_id);

ALTER TABLE product_questions ADD COLUMN topics_model VARCHAR(100);
