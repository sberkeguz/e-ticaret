-- Outbox: izinsiz (RabbitMQ 403) bir satır artık bütün olayları durdurmaz. Satır kenara alınır ve
-- next_attempt_at anına kadar beklenir; yalnız AYNI denemenin (attempt_id) sonraki olayları onu bekler,
-- çünkü backend eski sıralı olayı atlar (geç kalan olay sonrakinin arkasında kalırsa kaybolurdu).
-- Satır silinmez, atlanmaz.
--
-- Canlıda güvenli: iki kolon da NULL'a izinli ve varsayılansız (tablo yeniden yazılmaz, anlık).
-- Doldurma yalnız gönderilmemiş satırlara dokunur (birkaç satır); indeks yalnız onları içerir.
-- Tablo küçük (gönderilmiş satırlar düzenli silinir), bu yüzden CONCURRENTLY gerekmez; Prisma
-- migration'ı tek işlemde çalıştırır, CONCURRENTLY zaten işlem içinde çalışmaz.

-- Olayın ait olduğu ödeme denemesi. NULL: eski satır ya da denemesiz olay; sıra beklemesine katılmaz.
ALTER TABLE "iyzico"."outbox_messages" ADD COLUMN "attempt_id" UUID;

-- 403 sonrası bu andan önce tekrar denenmez (5 sn, 30 sn, 2 dk, sonra 5 dk). NULL: hemen gönderilebilir.
ALTER TABLE "iyzico"."outbox_messages" ADD COLUMN "next_attempt_at" TIMESTAMPTZ(3);

-- Dağıtım anında bekleyen satırlar: attempt_id yükten (payload.data.attemptId) alınır, yalnız geçerli
-- bir UUID ise. Bozuk ya da eksik değer migration'ı düşürmez (CASE dönüşümden önce bakar), NULL kalır.
-- Gönderilmiş satırlar sıralamaya katılmadığı için değiştirilmez.
UPDATE "iyzico"."outbox_messages"
   SET "attempt_id" = CASE
         WHEN "payload" -> 'data' ->> 'attemptId' ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
         THEN ("payload" -> 'data' ->> 'attemptId')::uuid
       END
 WHERE "published_at" IS NULL
   AND jsonb_typeof("payload" -> 'data') = 'object'
   AND "payload" -> 'data' ->> 'attemptId' ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';

-- Relay "aynı denemenin daha eski gönderilmemiş satırı var mı?" sorusunu her satır için sorar.
CREATE INDEX "ix_outbox_attempt_unpublished" ON "iyzico"."outbox_messages" ("attempt_id", "created_at")
    WHERE "published_at" IS NULL;
