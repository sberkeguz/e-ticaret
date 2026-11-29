-- Siparişin her ödeme denemesinin son bilinen sonucu. Ödeme olayları önce buraya işlenir (sıra
-- karşılaştırması yalnız aynı denemenin olayları arasında), ardından siparişin tüm denemelerinden
-- hangisinin siparişe sayılacağına karar verilir (PaymentAttemptReconciliation). Böylece kayıt
-- denemeden denemeye geçse de yerinden edilen denemenin parası kaybolmaz.
CREATE TABLE payment_attempt_outcomes (
    attempt_id         UUID           PRIMARY KEY,
    payment_id         BIGINT         NOT NULL REFERENCES payments (id),
    order_id           BIGINT         NOT NULL,
    status             VARCHAR(20)    NOT NULL,  -- SUCCEEDED | VERIFYING | FAILED | EXTRA_CHARGED
    iyzico_payment_id  VARCHAR(100),
    amount             NUMERIC(12,2),
    extra_charged      BOOLEAN        NOT NULL DEFAULT FALSE,  -- en az bir kez EXTRA_CHARGED bildirildi (kalıcı)
    last_sequence      BIGINT,
    alerted            BOOLEAN,                  -- null: bilinmiyor (bu tablodan önceki uyarı olabilir)
    updated_at         TIMESTAMPTZ    NOT NULL,
    CONSTRAINT ck_payment_attempt_outcomes_status
        CHECK (status IN ('SUCCEEDED', 'VERIFYING', 'FAILED', 'EXTRA_CHARGED'))
);
CREATE INDEX ix_payment_attempt_outcomes_payment ON payment_attempt_outcomes (payment_id);
CREATE INDEX ix_payment_attempt_outcomes_order ON payment_attempt_outcomes (order_id);

-- Backend'in bu sipariş için en son başlattığı deneme. attempt_id artık "siparişe sayılan deneme"
-- olabilir (başka denemenin parası sayıldıysa); sipariş beklemeye dönünce kayıt bu denemeye döner.
ALTER TABLE payments ADD COLUMN started_attempt_id UUID;
UPDATE payments SET started_attempt_id = attempt_id;

-- Sistemin kendisinin kapattığı uyarı (deneme sonradan siparişe sayıldı). Yalnız bunlar, deneme yeniden
-- sayılmaz olursa tekrar açılır; admin'in kapattığı uyarı yeniden açılmaz.
ALTER TABLE payment_alerts ADD COLUMN auto_resolved BOOLEAN NOT NULL DEFAULT FALSE;
