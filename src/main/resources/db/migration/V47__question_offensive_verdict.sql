-- Adminin "bu soruda küfür var mı?" kararı (sahip kararı 2026-12-18): küfür modelinin sonraki eğitimi için etiket.
-- NULL: karar verilmedi. Sorunun durumunu etkilemez; soru cevaplanabilir kalır. Kimin verdiği denetim kaydındadır.
-- Sorular artık kelime filtresinden geçmez; filter_reasons'a yalnızca AI_OFFENSIVE yazılır (eski etiketler durur).
ALTER TABLE product_questions
    ADD COLUMN offensive_verdict    BOOLEAN,
    ADD COLUMN offensive_verdict_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_product_questions_verdict_time CHECK ((offensive_verdict IS NULL) = (offensive_verdict_at IS NULL));
