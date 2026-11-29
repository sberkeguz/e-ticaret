-- İzlenen Ödeme Formu: iyzico'da formu iptal eden bir API yok; token ~30 dk ödenebilir kalır.
-- Yeni bir deneme eski formun yerine geçtiğinde eski deneme FAILED olur ama müşteri o formu hâlâ
-- ödeyebilir. form_watch_until doluysa satır izlenir: mutabakat formu iyzico'ya sormaya devam eder,
-- geç gelen ödeme FAILED → SUCCEEDED (ya da ikinci başarılı ödemeyse VERIFYING) olur. Kolon,
-- iyzico'dan kesin "kayıt yok / reddedildi" cevabı alınınca NULL yapılır.
ALTER TABLE "iyzico"."payment_attempts" ADD COLUMN "form_watch_until" TIMESTAMPTZ(3);

-- Mutabakatın izlenen formu en son sorduğu an (NULL: hiç sorulmadı). İzlenen formlar bu sırayla,
-- dönüşümlü sorulur: sonucu kesinleşmeyen eski formlar yeni formları aç bırakmaz.
ALTER TABLE "iyzico"."payment_attempts" ADD COLUMN "form_watch_checked_at" TIMESTAMPTZ(3);

-- Mutabakat yalnız izlenen satırları tarar; çoğu satırda form_watch_until NULL olduğundan kısmi indeks.
-- Sıralama: hiç sorulmamış önce, sonra en uzun süredir sorulmamış.
CREATE INDEX "ix_attempt_form_watch" ON "iyzico"."payment_attempts" ("form_watch_checked_at" ASC NULLS FIRST, "created_at")
    WHERE "form_watch_until" IS NOT NULL;

-- Dağıtım anındaki açık: bu sürümden önce yeni deneme tarafından sorulmadan iptal edilmiş, ömrü
-- henüz dolmamış olabilecek formlar (son 35 dk'da FAILED olmuş, token'lı satırlar) izlemeye alınır.
-- Güvenli taraf: kesin "kayıt yok" cevabı gelene kadar izlenir; gerçekten ödenmemişse yalnız
-- birkaç ek iyzico sorgusuna mal olur, ikinci olay yayınlanmaz.
UPDATE "iyzico"."payment_attempts"
   SET "form_watch_until" = "created_at" + interval '35 minutes'
 WHERE "status" = 'FAILED'
   AND "checkout_token" IS NOT NULL
   AND "updated_at" > now() - interval '35 minutes';
