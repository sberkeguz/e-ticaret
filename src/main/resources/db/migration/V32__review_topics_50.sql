-- Konu modeli v3: 28 başlangıç konusuna 22 yeni konu eklenir (sahip onayı 2026-12-05, toplam 50).
-- Kodlar modelin çıktısıdır; kayıt yoksa model o konuyu bulsa da yoruma bağlanmaz.
-- Aynı kod ya da açık bir konuyla aynı ad zaten varsa (ör. yapay zekânın önerdiği) dokunulmaz.
INSERT INTO review_topics (code, name, origin, product_types) VALUES
    ('IAD', 'İade/Değişim', 'SEED', NULL),
    ('EKR', 'Ekran/Görüntü', 'SEED', 'elektronik'),
    ('MLZ', 'Malzeme', 'SEED', NULL),
    ('KUR', 'Kurulum/Montaj', 'SEED', 'mobilya, cihaz'),
    ('HED', 'Hediyelik', 'SEED', NULL),
    ('GAR', 'Garanti/Servis', 'SEED', 'elektronik, cihaz'),
    ('YAZ', 'Yazılım/Uygulama', 'SEED', 'elektronik'),
    ('AKS', 'Aksesuar/Yedek Parça', 'SEED', NULL),
    ('MEV', 'Mevsime Uygunluk', 'SEED', 'giyim, ayakkabı'),
    ('FRM', 'Fermuar/Düğme/Kapak', 'SEED', 'giyim, çanta'),
    ('KAM', 'Kamera/Fotoğraf', 'SEED', 'telefon, elektronik'),
    ('MIK', 'Miktar/Gramaj', 'SEED', 'gıda, kozmetik, temizlik'),
    ('SAG', 'Sağlık/Güvenlik', 'SEED', 'oyuncak, bebek, mutfak'),
    ('TMZ', 'Temizleme/Yıkama', 'SEED', 'giyim, ev'),
    ('BAG', 'Bağlantı (Bluetooth/Wi-Fi)', 'SEED', 'elektronik'),
    ('AYV', 'Ayağı Vurma', 'SEED', 'ayakkabı'),
    ('ISI', 'Isınma/Sıcaklık', 'SEED', 'elektronik, mutfak'),
    ('DIK', 'Dikiş/İşçilik', 'SEED', 'giyim, ev tekstili'),
    ('SOL', 'Solma/Tüylenme/Boya Atma', 'SEED', 'giyim, ev tekstili'),
    ('UYM', 'Cihaz/Model Uyumu', 'SEED', 'aksesuar, yedek parça'),
    ('TBN', 'Taban/Kaymazlık', 'SEED', 'ayakkabı'),
    ('GUR', 'Gürültü', 'SEED', 'cihaz, beyaz eşya')
ON CONFLICT DO NOTHING;
