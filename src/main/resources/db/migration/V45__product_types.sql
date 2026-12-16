-- Ürün türü (mutlak plan adım 15). Tür sırası: admin ürün seçimi > kategori (admin seçimi ya da ad sözlüğü)
-- > yapay zekâ (ürün adından) > belirsiz. Türler ProductTypes'taki 16 anahtardır; uygulama denetler.

-- Admin'in kategoriye seçtiği tür (boşsa kategori adından sözlükle bulunur).
ALTER TABLE categories ADD COLUMN product_type VARCHAR(40);

-- Ürünün kendi türü: admin seçimi (ADMIN) ya da yapay zekâ tahmini (AI). Kategori türü burada saklanmaz,
-- her istekte hesaplanır.
ALTER TABLE products
    ADD COLUMN product_type VARCHAR(40),
    ADD COLUMN product_type_source VARCHAR(8),
    ADD COLUMN product_type_confidence REAL,
    -- Yapay zekânın baktığı ürün adı: ad değişince yeniden sorulur. Model emin değilse tür boş, ad dolu kalır.
    ADD COLUMN product_type_name VARCHAR(150),
    ADD CONSTRAINT chk_products_type_source CHECK (product_type_source IN ('ADMIN', 'AI')),
    ADD CONSTRAINT chk_products_admin_type CHECK (product_type_source <> 'ADMIN' OR product_type IS NOT NULL);

-- Yapay zekâya en son hangi ad için ne zaman soruldu (yanıt gelmezse zaman aşımıyla yeniden sorulur).
ALTER TABLE products
    ADD COLUMN product_type_requested_name VARCHAR(150),
    ADD COLUMN product_type_requested_at TIMESTAMPTZ;
