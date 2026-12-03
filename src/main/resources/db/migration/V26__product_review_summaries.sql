-- P13: yapay zekâ yorum özeti. Yalnızca ekleme yapar; mevcut satırlar ve sütunlar değişmez.

-- Ürün başına son kabul edilen özet. Özet türetilmiş veridir; kaybolursa yeniden istenir.
-- suppressed = true: özet içerik filtresine takıldı ya da özetin dayandığı bir yorumu admin gizledi;
-- saklanır ama mağazada gösterilmez.
CREATE TABLE product_review_summaries (
    product_id             BIGINT        PRIMARY KEY REFERENCES products (id),
    summary_text           TEXT          NOT NULL CHECK (char_length(summary_text) BETWEEN 1 AND 4000),
    based_on_review_count  INTEGER       NOT NULL CHECK (based_on_review_count >= 1),
    model_version          VARCHAR(100)  NOT NULL,
    generated_at           TIMESTAMPTZ   NOT NULL,
    received_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    source_content_version BIGINT        NOT NULL CHECK (source_content_version >= 1),
    request_id             UUID          NOT NULL,
    suppressed             BOOLEAN       NOT NULL DEFAULT false
);

-- Özet isteğinin durumu ürünün sayı satırında durur (outbox yok):
--  summary_request_id          son gönderilen isteğin messageId'si (ReviewSummaryFailed eşleştirmesi için)
--  summary_request_expires_at  istekteki expiresAt; bu ana kadar yanıt gelmezse istek yeniden gönderilir
--  summary_answered_version    yanıtı (özet ya da kalıcı hata) alınmış en büyük içerik sürümü
--  summary_min_version         bu sürümden eski özetler kabul edilmez (admin gizlemesi sonrası eski içerik)
--  summary_urgent              bir sonraki istek 5 dk bekleme süresini beklemeden gönderilir (admin gizlemesi)
ALTER TABLE product_review_stats
    ADD COLUMN summary_request_id         UUID,
    ADD COLUMN summary_request_expires_at TIMESTAMPTZ,
    ADD COLUMN summary_answered_version   BIGINT  NOT NULL DEFAULT 0,
    ADD COLUMN summary_min_version        BIGINT  NOT NULL DEFAULT 0,
    ADD COLUMN summary_urgent             BOOLEAN NOT NULL DEFAULT false;
