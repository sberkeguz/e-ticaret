-- Ürün yorumları ve puanlama. Yalnızca yeni tablolar ekler; mevcut tablolara tek etki order_items index'i.
-- Hiçbir yorum fiziksel olarak silinmez: kullanıcı silmesi status = 'DELETED' (yumuşak silme), düzenleme
-- eski sürümü product_review_revisions'a yazar.

-- Her satır bir yorum. Ürün ve kullanıcı id olarak tutulur; mağazaya yalnızca display_name gider
-- (kayıt anında hesaplanır: FULL "Berke Güz", MASKED "B**** G**", INITIALS "B. G.", ANON "Mağaza müşterisi").
--   filter_reasons : filtrenin yakaladığı sebep kodları, virgülle ayrılmış (yakalanan metnin kendisi değil)
--   reject_reason  : admin reddinin sebebi; FORMAT = okunması zor biçim (büyük harf / karakter tekrarı)
--   hide_note      : admin'in gizleme notu (yalnız admin ekranında)
CREATE TABLE product_reviews (
    id                BIGSERIAL    PRIMARY KEY,
    product_id        BIGINT       NOT NULL REFERENCES products (id),
    user_id           BIGINT       NOT NULL REFERENCES users (id),
    rating            SMALLINT     NOT NULL CHECK (rating BETWEEN 1 AND 5),
    -- char_length karakter (kod noktası) sayar; emoji tek karakterdir.
    body              TEXT         CHECK (body IS NULL OR char_length(body) BETWEEN 10 AND 2000),
    display_name      VARCHAR(130) NOT NULL,
    display_name_mode VARCHAR(10)  NOT NULL CHECK (display_name_mode IN ('FULL', 'MASKED', 'INITIALS', 'ANON')),
    status            VARCHAR(12)  NOT NULL
        CHECK (status IN ('PUBLISHED', 'IN_REVIEW', 'REJECTED', 'HIDDEN', 'DELETED')),
    filter_reasons    VARCHAR(200),
    reject_reason     VARCHAR(20)  CHECK (reject_reason IN ('LINK', 'CONTACT', 'INAPPROPRIATE', 'FORMAT')),
    hide_note         VARCHAR(500),
    helpful_count     INTEGER      NOT NULL DEFAULT 0 CHECK (helpful_count >= 0),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    edited_at         TIMESTAMPTZ,
    published_at      TIMESTAMPTZ,
    moderated_at      TIMESTAMPTZ,
    moderated_by      BIGINT       REFERENCES users (id),
    deleted_at        TIMESTAMPTZ
);

-- Kullanıcı başına üründe tek aktif yorum. Çift tıklama / iki sekme yarışında ikinci kayıt burada düşer.
-- DELETED satırlar dışarıda: silinen yorum kalır ve kullanıcı yeniden yazabilir. HIDDEN dahildir.
CREATE UNIQUE INDEX ux_product_reviews_one_active_per_user
    ON product_reviews (product_id, user_id) WHERE status <> 'DELETED';

-- Mağaza listesi ve sayıların yeniden hesaplanması (yalnızca yayındakiler).
CREATE INDEX ix_product_reviews_published
    ON product_reviews (product_id, created_at DESC, id DESC) WHERE status = 'PUBLISHED';
-- Kullanıcının kendi yorumları (Siparişlerim).
CREATE INDEX ix_product_reviews_user ON product_reviews (user_id);
-- Admin moderasyon listesi.
CREATE INDEX ix_product_reviews_status_created ON product_reviews (status, created_at DESC);

-- Düzenlemeden önceki sürüm; yalnızca eklenir.
CREATE TABLE product_review_revisions (
    id                BIGSERIAL    PRIMARY KEY,
    review_id         BIGINT       NOT NULL REFERENCES product_reviews (id),
    rating            SMALLINT     NOT NULL CHECK (rating BETWEEN 1 AND 5),
    body              TEXT,
    display_name      VARCHAR(130) NOT NULL,
    display_name_mode VARCHAR(10)  NOT NULL CHECK (display_name_mode IN ('FULL', 'MASKED', 'INITIALS', 'ANON')),
    status            VARCHAR(12)  NOT NULL
        CHECK (status IN ('PUBLISHED', 'IN_REVIEW', 'REJECTED', 'HIDDEN', 'DELETED')),
    written_at        TIMESTAMPTZ  NOT NULL,
    replaced_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_product_review_revisions_review ON product_review_revisions (review_id);

-- "Faydalı" oyları. Birincil anahtar aynı kişinin ikinci oyunu engeller.
CREATE TABLE review_votes (
    review_id  BIGINT      NOT NULL REFERENCES product_reviews (id),
    user_id    BIGINT      NOT NULL REFERENCES users (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (review_id, user_id)
);

-- Ürün başına sayılar; satır aynı zamanda ürün başına kilittir. Sayılar artırılıp azaltılmaz, her yazmada
-- ürünün PUBLISHED yorumlarından baştan hesaplanır (ReviewStatsService.recompute).
--   content_fingerprint : yayındaki metinli yorumların (id, puan, metin) md5 özeti; boş küme md5('')
--   content_version     : bu özet her değiştiğinde bir artar (yapay zekâ özetinin hangi sürüme ait olduğu)
--   summary_requested_* : yapay zekâ özetinin en son hangi sürüm için istendiği
CREATE TABLE product_review_stats (
    product_id                BIGINT      PRIMARY KEY REFERENCES products (id),
    rating_count              INTEGER     NOT NULL DEFAULT 0 CHECK (rating_count >= 0),
    rating_sum                BIGINT      NOT NULL DEFAULT 0 CHECK (rating_sum >= 0),
    text_count                INTEGER     NOT NULL DEFAULT 0 CHECK (text_count >= 0),
    count_1                   INTEGER     NOT NULL DEFAULT 0,
    count_2                   INTEGER     NOT NULL DEFAULT 0,
    count_3                   INTEGER     NOT NULL DEFAULT 0,
    count_4                   INTEGER     NOT NULL DEFAULT 0,
    count_5                   INTEGER     NOT NULL DEFAULT 0,
    content_version           BIGINT      NOT NULL DEFAULT 0,
    content_fingerprint       VARCHAR(32) NOT NULL DEFAULT md5(''),
    content_changed_at        TIMESTAMPTZ,
    summary_requested_version BIGINT      NOT NULL DEFAULT 0,
    summary_requested_at      TIMESTAMPTZ,
    updated_at                TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Yorum hakkı ve "Satın aldı" rozeti sorguları siparişlerde ürünü arar. Sipariş davranışını değiştirmez.
CREATE INDEX ix_order_items_order_product ON order_items (order_id, product_id);
