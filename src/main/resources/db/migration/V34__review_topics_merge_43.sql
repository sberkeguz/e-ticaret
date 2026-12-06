-- Konu modeli v5c: 50 konudan 7 zayıf konu benzerine katıldı, 43 konu (sahip onayı 2026-12-06).
--   UYM Cihaz/Model Uyumu, AKS Aksesuar/Yedek Parça, ETK Etki, PRF Performans -> KAL Kalite
--   EGL Eğlence, SAG Sağlık/Güvenlik                                          -> COC Yaş Uygunluğu
--   HED Hediyelik                                                             -> PKT Paketleme
-- Admin panelindeki "birleştir" ile aynı iş (ReviewAiAdmin.merge): kaynağın yorum bağları hedefe de yazılır, kaynak
-- CLOSED + merged_into olur; model eski kodu üretirse handler onu hedefe yazar. Yalnız iki konu da hâlâ açık (ACTIVE)
-- ve kaynak hâlâ ilk tohum (SEED) ise uygulanır: admin bu konulara dokunduysa kararı korunur. Bu migration silmez;
-- kaynak konu satırı kalır (kapalı konu mağazada görünmez). Eski bağlar yorum yeniden incelenince (V33) model
-- bağlarıyla birlikte yenilenir; admin konu düzeltmesi olan yorumlarda kalır. Denetim kaydı yazılmaz (iz bu dosya).
CREATE TEMPORARY TABLE v34_merge (source_code VARCHAR(40), target_code VARCHAR(40)) ON COMMIT DROP;
INSERT INTO v34_merge VALUES
    ('UYM', 'KAL'), ('AKS', 'KAL'), ('ETK', 'KAL'), ('PRF', 'KAL'),
    ('EGL', 'COC'), ('SAG', 'COC'),
    ('HED', 'PKT');

CREATE TEMPORARY TABLE v34_pair ON COMMIT DROP AS
SELECT s.id AS source_id, t.id AS target_id
  FROM v34_merge m
  JOIN review_topics s ON s.code = m.source_code AND s.status = 'ACTIVE' AND s.origin = 'SEED'
  JOIN review_topics t ON t.code = m.target_code AND t.status = 'ACTIVE';

INSERT INTO product_review_topics (review_id, topic_id, source)
SELECT pt.review_id, p.target_id, pt.source
  FROM product_review_topics pt
  JOIN v34_pair p ON p.source_id = pt.topic_id
ON CONFLICT DO NOTHING;

-- Daha önce kaynağa birleştirilmiş konular da hedefe yönelir.
UPDATE review_topics r SET merged_into = p.target_id, updated_at = now()
  FROM v34_pair p
 WHERE r.merged_into = p.source_id;

UPDATE review_topics r SET status = 'CLOSED', merged_into = p.target_id, updated_at = now()
  FROM v34_pair p
 WHERE r.id = p.source_id;
