-- Ürünle ilgisiz yorum (sahip kararı 2026-12-11): yeni ret sebebi OFF_PRODUCT ("ürünle ilgisiz").
-- Yalnız izin listeleri genişler; mevcut satırlar değişmez.
ALTER TABLE product_reviews DROP CONSTRAINT IF EXISTS product_reviews_reject_reason_check;
ALTER TABLE product_reviews ADD CONSTRAINT product_reviews_reject_reason_check
    CHECK (reject_reason IN ('LINK', 'CONTACT', 'INAPPROPRIATE', 'FORMAT', 'OFF_PRODUCT'));

ALTER TABLE product_reviews DROP CONSTRAINT IF EXISTS product_reviews_reject_reasons_check;
ALTER TABLE product_reviews ADD CONSTRAINT product_reviews_reject_reasons_check
    CHECK (reject_reasons ~ '^(LINK|CONTACT|INAPPROPRIATE|FORMAT|OFF_PRODUCT)(,(LINK|CONTACT|INAPPROPRIATE|FORMAT|OFF_PRODUCT))*$');
