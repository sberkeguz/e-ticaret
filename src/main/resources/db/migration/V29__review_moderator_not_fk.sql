-- moderated_by artık yabancı anahtar değil: yorum yönetmiş bir admin hesabı silinebilsin. Değer (id) durur,
-- veri silinmez; işlemin kalıcı kaydı zaten admin_audit_log'dadır (orada da actor_user_id yabancı anahtar değildir).
ALTER TABLE product_reviews DROP CONSTRAINT product_reviews_moderated_by_fkey;
