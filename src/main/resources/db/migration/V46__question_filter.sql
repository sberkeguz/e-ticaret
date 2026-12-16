-- Ürün sorularına küfür filtresi ve küfür yapay zekâsı (yorumlarla aynı kurallar).
-- filter_reasons: virgülle ayrılmış FilterReason adları (ör. "LINK,PROFANITY"); temizse NULL.
-- Ağır küfür (PROFANITY_SEVERE) soruyu sorulduğu anda REJECTED yapar; diğerleri ve yapay zekâ yalnızca etiket
-- koyar, kararı admin verir. Soru metni yapay zekâ olayına girmez; yalnız puan gelir.
ALTER TABLE product_questions
    ADD COLUMN filter_reasons  VARCHAR(200),
    ADD COLUMN offensive_score REAL CHECK (offensive_score IS NULL OR offensive_score BETWEEN 0 AND 1),
    ADD COLUMN ai_checked_at   TIMESTAMPTZ,
    ADD COLUMN ai_requested_at TIMESTAMPTZ;

-- Yapay zekâya sorulacak bekleyen sorular.
CREATE INDEX ix_product_questions_ai_due ON product_questions (id)
    WHERE status = 'PENDING' AND ai_checked_at IS NULL;
