-- Misafir alışverişi: hesabı olmayan müşteri de sipariş verebilir.
-- Misafir siparişinde user_id boştur; sipariş, yalnız müşteriye bir kez gösterilen gizli takip
-- anahtarıyla açılır. Veritabanında anahtarın kendisi değil SHA-256 özeti (hex) tutulur.
ALTER TABLE orders ALTER COLUMN user_id DROP NOT NULL;

ALTER TABLE orders ADD COLUMN guest_email VARCHAR(254);
ALTER TABLE orders ADD COLUMN guest_token_hash VARCHAR(64);
-- Kötüye kullanım sınırı (IP başına bekleyen sipariş ve saatlik deneme) için.
ALTER TABLE orders ADD COLUMN guest_ip VARCHAR(45);
-- Siparişi açan isteğin anahtarının (Idempotency-Key) SHA-256 özeti. Cevabı alamayıp aynı anahtarla tekrar
-- deneyen misafire yeni sipariş açılmaz, aynı sipariş döner (çift çekim olmasın, sipariş kaybolmasın).
ALTER TABLE orders ADD COLUMN guest_request_key_hash VARCHAR(64);

-- Sipariş ya bir hesaba ya da misafire aittir; ikisi birden ya da hiçbiri olamaz.
ALTER TABLE orders ADD CONSTRAINT ck_orders_owner CHECK (
    (user_id IS NOT NULL AND guest_token_hash IS NULL AND guest_email IS NULL AND guest_ip IS NULL
        AND guest_request_key_hash IS NULL)
    OR (user_id IS NULL AND guest_token_hash IS NOT NULL AND guest_email IS NOT NULL AND guest_ip IS NOT NULL
        AND guest_request_key_hash IS NOT NULL)
);

CREATE UNIQUE INDEX ux_orders_guest_request_key_hash ON orders (guest_request_key_hash) WHERE guest_request_key_hash IS NOT NULL;
CREATE UNIQUE INDEX ux_orders_guest_token_hash ON orders (guest_token_hash) WHERE guest_token_hash IS NOT NULL;
CREATE INDEX ix_orders_guest_ip_created ON orders (guest_ip, created_at) WHERE guest_ip IS NOT NULL;
CREATE INDEX ix_orders_guest_email_created ON orders (guest_email, created_at) WHERE guest_email IS NOT NULL;

-- Misafir ödeme denemeleri (saatlik sınır). Ayrı işlemde yazılır: kart reddedilip sipariş geri
-- alınsa da deneme sayılır (çalıntı kart denemelerine karşı). Bir günden eski satırlar silinir.
CREATE TABLE guest_checkout_attempts (
    id         BIGSERIAL    PRIMARY KEY,
    ip         VARCHAR(45)  NOT NULL,
    email      VARCHAR(254) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_guest_attempts_ip_created ON guest_checkout_attempts (ip, created_at);
CREATE INDEX ix_guest_attempts_email_created ON guest_checkout_attempts (email, created_at);
CREATE INDEX ix_guest_attempts_created ON guest_checkout_attempts (created_at);
