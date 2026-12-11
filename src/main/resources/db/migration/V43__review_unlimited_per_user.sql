-- SINIRSIZ YORUM (sahip kararı 2026-12-11): kullanıcı aynı ürüne birden fazla yorum yazabilir.
-- Yalnız tekillik index'i kalkar; hiçbir satır değişmez ya da silinmez.
-- Geri almak için yeni bir migration'da (önce aynı ürüne birden fazla aktif yorumu olanlar için sahibe sorulur):
--   CREATE UNIQUE INDEX ux_product_reviews_one_active_per_user
--       ON product_reviews (product_id, user_id) WHERE status <> 'DELETED';
DROP INDEX IF EXISTS ux_product_reviews_one_active_per_user;
