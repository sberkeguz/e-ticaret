-- Birden fazla ret sebebi (sahip isteği 2026-12-09): admin bir yorumu reddederken birkaç sebep seçebilir.
-- reject_reasons: enum sırasında, virgülle ayrılmış kodlar. reject_reason (ilk sebep) eski istemciler için kalır.
-- Mevcut retler tek sebepleriyle taşınır. Silme yok.
ALTER TABLE product_reviews ADD COLUMN reject_reasons VARCHAR(60)
    CHECK (reject_reasons ~ '^(LINK|CONTACT|INAPPROPRIATE|FORMAT)(,(LINK|CONTACT|INAPPROPRIATE|FORMAT))*$');

UPDATE product_reviews SET reject_reasons = reject_reason WHERE reject_reason IS NOT NULL;
