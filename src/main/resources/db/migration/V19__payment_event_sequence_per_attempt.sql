-- Olay sıra numarası (last_event_sequence) iyzico-service'te tüm denemeler için ortak bir sayaçtır;
-- bu alan o sıranın hangi denemenin olayından geldiğini tutar.
-- V20 (payment_attempt_outcomes) ile sıra deneme başına o tabloda tutulur ve karar için bu alan
-- OKUNMAZ. Yalnız iki amaçla kalır: (1) V20 öncesinden kalan kaydın denemesi için tablo satırı yoksa
-- ilk satır last_event_sequence'ten, yalnız bu alan o denemeyi gösteriyorsa tohumlanır (eski olay yine
-- eski sayılır); (2) bilgi amaçlı, kaydın baktığı denemenin tablodaki son sırası buraya da yazılır.
-- Mevcut satırlarda sıra, önceki kodun karşılaştırdığı gibi kaydın güncel denemesine ait sayılır.
ALTER TABLE payments ADD COLUMN last_event_attempt_id UUID;
UPDATE payments SET last_event_attempt_id = attempt_id WHERE last_event_sequence IS NOT NULL;
