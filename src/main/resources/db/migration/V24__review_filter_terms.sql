-- Yorum filtresinin yasaklı kelime listesi. Admin ekranından güncellenir, kod değişmez; uygulama listeyi
-- 60 sn önbellekte tutar.
--   term            : girildiği haliyle kelime
--   normalized_term : eşleştirme biçimi (TextNormalizer.normalizeTerm(term, match_type)): küçük harf, tekrar
--                     eden harfler tek ("yarrak" → "yarak"), tek kelime. WORD/PREFIX'te Türkçe harfler düz
--                     (yalnızca a–z); EXACT'te ç, ğ, ö, ş, ü korunur
--   match_type      : WORD tam kelime, PREFIX kelime başı ("salak" → "salaklar"), EXACT Türkçe harfiyle tam
--                     kelime (düz hali başka dilde masum olan terimler: "piç" yakalanır, İngilizce "pic" değil)
CREATE TABLE review_filter_terms (
    id              BIGSERIAL    PRIMARY KEY,
    term            VARCHAR(100) NOT NULL,
    normalized_term VARCHAR(50)  NOT NULL UNIQUE CHECK (
        normalized_term ~ '^[a-z]{2,50}$'
        OR (match_type = 'EXACT' AND normalized_term ~ '^[a-zçğöşü]{2,50}$')),
    match_type      VARCHAR(10)  NOT NULL CHECK (match_type IN ('WORD', 'PREFIX', 'EXACT')),
    active          BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    created_by      BIGINT
);

-- Kısa başlangıç listesi; sahip admin ekranından genişletir. Bir manav/market mağazasında yanlış alarm
-- verecek kelimeler bilerek yok ("mal", "hıyar", "eşek" gibi) ve PREFIX yalnızca masum kelime başı
-- olmayanlarda kullanıldı (ör. "sik" yok, çünkü "şikayet" de öyle başlar).
INSERT INTO review_filter_terms (term, normalized_term, match_type) VALUES
    ('salak',      'salak',      'PREFIX'),
    ('aptal',      'aptal',      'PREFIX'),
    ('gerizekalı', 'gerizekali', 'PREFIX'),
    ('ahmak',      'ahmak',      'PREFIX'),
    ('dangalak',   'dangalak',   'PREFIX'),
    ('şerefsiz',   'serefsiz',   'PREFIX'),
    ('haysiyetsiz','haysiyetsiz','PREFIX'),
    ('pezevenk',   'pezevenk',   'PREFIX'),
    ('orospu',     'orospu',     'PREFIX'),
    ('kahpe',      'kahpe',      'PREFIX'),
    ('yavşak',     'yavsak',     'PREFIX'),
    ('ibne',       'ibne',       'PREFIX'),
    ('sürtük',     'surtuk',     'PREFIX'),
    ('gavat',      'gavat',      'PREFIX'),
    ('götveren',   'gotveren',   'PREFIX'),
    ('siktir',     'siktir',     'PREFIX'),
    ('sikerim',    'sikerim',    'WORD'),
    ('sikeyim',    'sikeyim',    'WORD'),
    ('yarrak',     'yarak',      'WORD'),
    ('puşt',       'pust',       'WORD'),
    ('piç',        'piç',        'EXACT'),
    ('amk',        'amk',        'WORD'),
    ('aq',         'aq',         'WORD');
