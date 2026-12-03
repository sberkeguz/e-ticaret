-- P13: gönderilen özet istekleri ve bekleme sınırları. Yalnızca ekleme yapar; türetilmiş veridir.

-- Yayınlanmak üzere olan (ve yayınlanmış) özet istekleri; yayından ÖNCE yazılır. ReviewSummaryGenerated ancak
-- buradaki bir istekle (aynı kimlik, ürün ve içerik sürümü) eşleşirse kabul edilir. 24 saatten eskiler, ürünün
-- sonraki isteğinde silinir. Yorum metni ve kişisel veri içermez.
CREATE TABLE review_summary_requests (
    request_id      UUID        PRIMARY KEY,
    product_id      BIGINT      NOT NULL REFERENCES product_review_stats (product_id) ON DELETE CASCADE,
    content_version BIGINT      NOT NULL CHECK (content_version >= 1),
    sent_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_review_summary_requests_product ON review_summary_requests (product_id);

--  content_pending_since  henüz istenmemiş ilk içerik değişikliğinin anı; istenmemiş değişiklik yoksa NULL.
--                         Bekleme süresi (debounce) her değişiklikte baştan başlar; bu an üst sınırı verir.
--  summary_pending_at     son yayın denemesinin başladığı an (yayından önce yazılır)
ALTER TABLE product_review_stats
    ADD COLUMN content_pending_since TIMESTAMPTZ,
    ADD COLUMN summary_pending_at    TIMESTAMPTZ;

UPDATE product_review_stats
   SET content_pending_since = coalesce(content_changed_at, now())
 WHERE content_version > summary_requested_version;
