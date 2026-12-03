-- Yayınlanmak üzere olan özet isteğinin messageId'si; yayından ÖNCE yazılır. Kalıcı hata, yayın onayı ile
-- "istendi" işareti arasında gelirse summary_request_id henüz yoktur; hata bu sütunla eşleşir.
ALTER TABLE product_review_stats ADD COLUMN summary_pending_request_id UUID;
