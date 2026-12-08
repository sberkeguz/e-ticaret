-- İade talebi (sahip kararı 2026-12-07): müşteri (hesaplı ya da misafir) teslimden sonra 14 gün içinde ürün ürün
-- iade talebi açar; admin onaylar ya da reddeder. Para iadesini admin iyzico panelinden elle yapar ve burada
-- "para iade edildi" diye işaretler; site iyzico'ya iade isteği göndermez (otomatik iade yok).
-- Durumlar: REQUESTED -> APPROVED -> REFUNDED, ya da REQUESTED -> REJECTED. Satır silinmez.
CREATE TABLE return_requests (
    id             BIGSERIAL     PRIMARY KEY,
    order_id       BIGINT        NOT NULL REFERENCES orders (id),
    status         VARCHAR(20)   NOT NULL CHECK (status IN ('REQUESTED', 'APPROVED', 'REJECTED', 'REFUNDED')),
    -- Müşterinin yazdığı sebep (loglanmaz).
    reason         VARCHAR(500)  NOT NULL,
    -- Talepteki ürünlerin toplamı (sipariş anındaki fiyatla); admin bu tutarı iade eder.
    amount         NUMERIC(12, 2) NOT NULL CHECK (amount >= 0),
    admin_note     VARCHAR(500),
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    decided_at     TIMESTAMPTZ,
    decided_by     BIGINT        REFERENCES users (id),
    refunded_at    TIMESTAMPTZ,
    refunded_by    BIGINT        REFERENCES users (id)
);

CREATE INDEX idx_return_requests_order ON return_requests (order_id);
CREATE INDEX idx_return_requests_status ON return_requests (status, created_at);

CREATE TABLE return_request_items (
    id                BIGSERIAL PRIMARY KEY,
    return_request_id BIGINT    NOT NULL REFERENCES return_requests (id),
    order_item_id     BIGINT    NOT NULL REFERENCES order_items (id),
    quantity          INT       NOT NULL CHECK (quantity > 0),
    UNIQUE (return_request_id, order_item_id)
);

CREATE INDEX idx_return_request_items_order_item ON return_request_items (order_item_id);
