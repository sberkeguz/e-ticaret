-- Ürünle ilgisiz yorum kuralı (V41) için konu türü düzeltmesi (Müdür bulgusu 2026-12-11).
-- Bu konular gıdada ve telefonda da doğal olarak geçer ("mis kokulu portakal", "telefonun rengi"); türleri
-- eksik kalırsa doğru yorumlar "ilgisiz" diye incelemeye çekilir ve konu süzgeçten kaybolur.
--   Renk (RNK) ve Yaş Uygunluğu (COC): her üründe geçer → genel (tür yok).
--   Koku (KOK) ve Mevsime Uygunluk (MEV): gıda eklenir.
-- Yalnız tohum (SEED) konular; admin'in onayladığı yapay zekâ konularına dokunulmaz. Yorum satırı değişmez.
UPDATE review_topics SET product_types = NULL, updated_at = now() WHERE code IN ('RNK', 'COC') AND origin = 'SEED';
UPDATE review_topics SET product_types = 'kozmetik, temizlik, parfüm, gıda', updated_at = now()
 WHERE code = 'KOK' AND origin = 'SEED' AND product_types = 'kozmetik, temizlik, parfüm';
UPDATE review_topics SET product_types = 'giyim, ayakkabı, gıda', updated_at = now()
 WHERE code = 'MEV' AND origin = 'SEED' AND product_types = 'giyim, ayakkabı';
