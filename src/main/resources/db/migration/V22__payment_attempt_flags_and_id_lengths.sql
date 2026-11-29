-- Denemenin "para çekilmiş olabilir" (VERIFYING) bildirildiğinin kalıcı işareti. extra_charged gibi teslim
-- sırasından bağımsız yazılır; deneme sonradan FAILED olsa da siparişe sayılmadıkça admin uyarısı açılır.
-- iyzico-service VERIFYING → FAILED kararını "iyzico'da belirli süre kayıt yok" çıkarımıyla da verdiği için
-- FAILED para çekilmediğinin kesin kanıtı sayılmaz (fazla uyarı, kayıp paradan iyidir).
ALTER TABLE payment_attempt_outcomes ADD COLUMN verifying_reported BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE payment_attempt_outcomes SET verifying_reported = TRUE WHERE status = 'VERIFYING';

-- iyzico ödeme numarası alanları payments.token (VARCHAR(255)) ile hizalanır: eski kayıtlarda deneme satırı
-- token'dan tohumlanır, uyarı da deneme satırından yazılır. Daha dar alan olayı veritabanı hatasıyla
-- işlenemez (tekrar deneme → DLQ) bırakırdı. Genişletme mevcut veriyi değiştirmez.
ALTER TABLE payment_attempt_outcomes ALTER COLUMN iyzico_payment_id TYPE VARCHAR(255);
ALTER TABLE payment_alerts ALTER COLUMN iyzico_payment_id TYPE VARCHAR(255);
