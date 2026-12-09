-- "Kesin küfür" işareti (sahip kararı 2026-12-09): işaretli kelime geçen yorum yöneticiye sorulmadan reddedilir
-- (REJECTED, sebep INAPPROPRIATE, filter_reasons PROFANITY_SEVERE). İşaretsiz kelimeler eskisi gibi incelemeye düşürür.
-- Yalnız yeni kaydedilen/düzenlenen yorumları etkiler; incelemede bekleyen ya da yayındaki yorumlara dokunulmaz.
-- Başlangıçta işaretlenenler: cinsel küfür, ağır hakaret ve aşağılayıcı kelimeler. Hafif hakaretler (salak, aptal,
-- gerizekalı, ahmak, dangalak, şerefsiz, haysiyetsiz, lan, ulan) yöneticiye gitmeye devam eder. Admin ekranından
-- değiştirilebilir. Silme yok.
-- Listede başlangıç kaydında olmayan çekimler (yarag, puştlar, puştluk, piçler, piçlik) yöneticinin sonradan
-- eklediği kelimelerdir; yoksa UPDATE onları atlar, zararı yok.
ALTER TABLE review_filter_terms ADD COLUMN severe BOOLEAN NOT NULL DEFAULT false;

UPDATE review_filter_terms SET severe = true
 WHERE normalized_term IN ('orospu', 'kahpe', 'pezevenk', 'yavsak', 'ibne', 'surtuk', 'gavat', 'gotveren', 'siktir',
                           'sikerim', 'sikeyim', 'yarak', 'yarag', 'pust', 'puştlar', 'puştluk', 'piç', 'piçler',
                           'piçlik', 'amk', 'aq');
