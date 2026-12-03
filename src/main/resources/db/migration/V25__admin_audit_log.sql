-- Admin işlemlerinin genel kaydı (ilk kullanan: yorum moderasyonu). Yalnızca eklenir.
--   actor_user_id : işlemi yapan admin. Kasıtlı olarak yabancı anahtar değil: kullanıcı silinse de kayıt kalır.
--   action        : sabit işlem kodu (ör. REVIEW_HIDE)
--   target_type   : sabit hedef türü (ör. REVIEW), target_id hedefin id'si
--   details       : işleme özgü ek bilgi; yorum metni ve kişisel veri YAZILMAZ (gizleme notu yazılabilir)
CREATE TABLE admin_audit_log (
    id            BIGSERIAL   PRIMARY KEY,
    actor_user_id BIGINT      NOT NULL,
    action        VARCHAR(60) NOT NULL,
    target_type   VARCHAR(40) NOT NULL,
    target_id     VARCHAR(64) NOT NULL,
    details       JSONB,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX ix_admin_audit_log_target ON admin_audit_log (target_type, target_id);
CREATE INDEX ix_admin_audit_log_created ON admin_audit_log (created_at DESC);

-- Kayıt değiştirilemez ve silinemez: UPDATE, DELETE ve TRUNCATE hata verir. Satır tetikleyicisi TRUNCATE'te
-- çalışmadığı için TRUNCATE ayrı bir komut tetikleyicisiyle (FOR EACH STATEMENT) engellenir.
CREATE FUNCTION admin_audit_log_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'admin_audit_log yalnızca eklenir; % yapılamaz', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER tr_admin_audit_log_append_only
    BEFORE UPDATE OR DELETE ON admin_audit_log
    FOR EACH ROW EXECUTE FUNCTION admin_audit_log_append_only();

CREATE TRIGGER tr_admin_audit_log_no_truncate
    BEFORE TRUNCATE ON admin_audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION admin_audit_log_append_only();
