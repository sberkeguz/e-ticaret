-- Yorum analizi: puan-metin çelişkisi ve konular (services/review-ai-service/README.md, "Analiz sözleşmesi").
--
-- Analiz yorumun o anki (puan, metin) çiftine bağlıdır: girdi imzası md5(rating || ':' || body). Yorum
-- düzenlenince imza değişir; eski karar kendiliğinden geçersizdir (yorum yeniden sayılır, yeni analiz istenir).
ALTER TABLE product_reviews
    ADD COLUMN analysis_input           VARCHAR(32),
    ADD COLUMN analysis_requested_input VARCHAR(32),
    ADD COLUMN analysis_requested_at    TIMESTAMPTZ,
    ADD COLUMN analyzed_at              TIMESTAMPTZ,
    ADD COLUMN analysis_model           VARCHAR(100),
    ADD COLUMN mismatch_state           VARCHAR(16) NOT NULL DEFAULT 'NONE',
    ADD COLUMN mismatch_score           DOUBLE PRECISION,
    ADD COLUMN sentiment_positive       DOUBLE PRECISION,
    ADD COLUMN topics_fixed_input       VARCHAR(32),
    -- NONE: henüz karar yok | OK: çelişki yok | QUEUE: admin kontrol edecek (sayılır) |
    -- EXCLUDED: iki model de çelişki dedi (ortalamaya girmez) | ADMIN_OK / ADMIN_MISMATCH: admin kararı
    ADD CONSTRAINT chk_product_reviews_mismatch_state
        CHECK (mismatch_state IN ('NONE', 'OK', 'QUEUE', 'EXCLUDED', 'ADMIN_OK', 'ADMIN_MISMATCH'));

CREATE INDEX idx_product_reviews_mismatch_queue ON product_reviews (analyzed_at) WHERE mismatch_state = 'QUEUE';

CREATE TABLE review_topics (
    id             BIGSERIAL PRIMARY KEY,
    code           VARCHAR(40)  NOT NULL UNIQUE,
    name           VARCHAR(60)  NOT NULL,
    -- PROPOSED: yapay zekâ önerdi, admin onayı bekliyor | ACTIVE | CLOSED: kapatıldı ya da birleştirildi |
    -- REJECTED: öneri reddedildi. Satır hiç silinmez.
    status         VARCHAR(10)  NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('PROPOSED', 'ACTIVE', 'CLOSED', 'REJECTED')),
    origin         VARCHAR(6)   NOT NULL CHECK (origin IN ('SEED', 'AI')),
    product_types  VARCHAR(400),
    keywords       VARCHAR(400),
    proposed_count INT,
    merged_into    BIGINT REFERENCES review_topics (id),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_review_topics_open_name ON review_topics (lower(name)) WHERE status IN ('PROPOSED', 'ACTIVE');

CREATE TABLE product_review_topics (
    review_id BIGINT     NOT NULL REFERENCES product_reviews (id) ON DELETE CASCADE,
    topic_id  BIGINT     NOT NULL REFERENCES review_topics (id),
    source    VARCHAR(6) NOT NULL CHECK (source IN ('AI', 'ADMIN')),
    PRIMARY KEY (review_id, topic_id)
);
CREATE INDEX idx_product_review_topics_topic ON product_review_topics (topic_id, review_id);

-- Admin düzeltmeleri: modelin sonraki eğitimi için. O anki puan ve metin saklanır (yorum sonra değişebilir).
CREATE TABLE review_ai_feedback (
    id         BIGSERIAL PRIMARY KEY,
    review_id  BIGINT       NOT NULL REFERENCES product_reviews (id) ON DELETE CASCADE,
    kind       VARCHAR(10)  NOT NULL CHECK (kind IN ('MISMATCH', 'TOPICS')),
    rating     SMALLINT     NOT NULL,
    body       TEXT         NOT NULL,
    label      VARCHAR(400) NOT NULL,
    admin_id   BIGINT       NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_review_ai_feedback_review ON review_ai_feedback (review_id);

-- Başlangıç konuları (taslak; sahip admin ekranından adını değiştirip kapatabilir). Kodlar modelin çıktısıdır.
INSERT INTO review_topics (code, name, origin, product_types) VALUES
    ('KAL', 'Kalite', 'SEED', NULL),
    ('FP', 'Fiyat/Performans', 'SEED', NULL),
    ('KRG', 'Kargo/Teslimat', 'SEED', NULL),
    ('PKT', 'Paketleme', 'SEED', NULL),
    ('SAT', 'Satıcı/Hizmet', 'SEED', NULL),
    ('GRS', 'Görselle Uyum', 'SEED', NULL),
    ('YNL', 'Yanlış/Eksik Ürün', 'SEED', NULL),
    ('ARZ', 'Arızalı/Kusurlu', 'SEED', NULL),
    ('DAY', 'Dayanıklılık', 'SEED', NULL),
    ('KUL', 'Kullanım Kolaylığı', 'SEED', NULL),
    ('TSR', 'Görünüm/Tasarım', 'SEED', NULL),
    ('BOY', 'Boyut/Ağırlık', 'SEED', NULL),
    ('ORJ', 'Orijinallik', 'SEED', NULL),
    ('BED', 'Beden/Kalıp', 'SEED', 'giyim, ayakkabı'),
    ('KUM', 'Kumaş/Doku', 'SEED', 'giyim, ev tekstili'),
    ('RNK', 'Renk', 'SEED', 'giyim, aksesuar, ev'),
    ('RHT', 'Rahatlık', 'SEED', 'giyim, ayakkabı, mobilya'),
    ('KOK', 'Koku', 'SEED', 'kozmetik, temizlik, parfüm'),
    ('ETK', 'Etki', 'SEED', 'kozmetik, temizlik, takviye'),
    ('PRF', 'Performans', 'SEED', 'elektronik, alet, cihaz'),
    ('PIL', 'Pil/Şarj', 'SEED', 'elektronik'),
    ('SES', 'Ses', 'SEED', 'elektronik, oyuncak'),
    ('COC', 'Yaş Uygunluğu', 'SEED', 'oyuncak, bebek, çocuk kitabı'),
    ('EGL', 'Eğlence', 'SEED', 'oyun, oyuncak'),
    ('ICR', 'İçerik', 'SEED', 'kitap, oyun'),
    ('BSK', 'Baskı/Kâğıt', 'SEED', 'kitap, kırtasiye'),
    ('LEZ', 'Lezzet', 'SEED', 'gıda'),
    ('TAZ', 'Tazelik/SKT', 'SEED', 'gıda, kozmetik, ilaç');
