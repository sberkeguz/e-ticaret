-- Ürün soru-cevap (sahip kararı 2026-12-15): herkes (misafir dahil) soru sorar, yalnızca admin cevaplar,
-- soru admin cevaplayıp yayınlayana kadar mağazada görünmez. Satırlar silinmez; admin reddederse REJECTED olur.
-- Misafirin IP'si saklanmaz (hız sınırı bellekte, ProductQuestionRateLimiter).
CREATE TABLE product_questions (
    id          BIGSERIAL    PRIMARY KEY,
    product_id  BIGINT       NOT NULL REFERENCES products (id),
    -- null: misafir
    user_id     BIGINT       REFERENCES users (id),
    -- Mağazada görünen ad, soru anında hesaplanır (üye: gizlenmiş ad, misafir: "Misafir").
    asker_name  VARCHAR(130) NOT NULL,
    question    TEXT         NOT NULL CHECK (char_length(question) BETWEEN 10 AND 500),
    answer      TEXT         CHECK (answer IS NULL OR char_length(answer) BETWEEN 2 AND 2000),
    status      VARCHAR(16)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'REJECTED')),
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    answered_at TIMESTAMPTZ,
    answered_by BIGINT       REFERENCES users (id),
    -- Admin işlemlerinde iyimser kilit: istek gördüğü sürümü taşır, uyuşmazsa 409 (eski ekranla ezme olmaz).
    version     INTEGER      NOT NULL DEFAULT 0,
    CONSTRAINT ck_product_questions_published_has_answer CHECK (status <> 'PUBLISHED' OR answer IS NOT NULL)
);

CREATE INDEX ix_product_questions_published ON product_questions (product_id, answered_at DESC) WHERE status = 'PUBLISHED';
CREATE INDEX ix_product_questions_status ON product_questions (status, created_at);
CREATE INDEX ix_product_questions_user ON product_questions (user_id, product_id) WHERE user_id IS NOT NULL;
