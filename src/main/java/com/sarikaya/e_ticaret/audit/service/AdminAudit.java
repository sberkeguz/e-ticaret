package com.sarikaya.e_ticaret.audit.service;

import com.sarikaya.e_ticaret.audit.entity.AdminAuditEntry;
import com.sarikaya.e_ticaret.audit.repository.AdminAuditRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Admin işlemlerini admin_audit_log'a yazar.
 * <p>
 * Çağıranın transaction'ına katılır (MANDATORY; transaction yoksa hata): işlemin kendisi geri alınırsa kayıt
 * da geri alınır, işlem kaydedilirse kayıt da kaydedilir. Yani "işlem oldu ama kaydı yok" ya da "kaydı var
 * ama işlem olmadı" durumu oluşmaz.
 * <p>
 * details'e yorum metni, ad, kullanıcı adı, e-posta, telefon gibi kişisel veri konmamalıdır; yalnızca işleme
 * özgü kısa bilgi (ör. gizleme notu, ret sebebi kodu). Bu kuralı çağıran uygular, burada denetlenmez.
 */
@Service
public class AdminAudit {
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]*");

    private final AdminAuditRepository repository;

    public AdminAudit(AdminAuditRepository repository) {
        this.repository = repository;
    }

    /**
     * @param action     sabit işlem kodu, büyük harf ve alt çizgi (ör. REVIEW_HIDE), en çok 60 karakter
     * @param targetType sabit hedef türü (ör. REVIEW), en çok 40 karakter
     * @param targetId   hedefin id'si, en çok 64 karakter
     * @param details    ek bilgi ya da null
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(long actorUserId, String action, String targetType, String targetId, Map<String, ?> details) {
        requireCode(action, 60, "action");
        requireCode(targetType, 40, "targetType");
        if (targetId == null || targetId.isBlank() || targetId.length() > 64) {
            throw new IllegalArgumentException("targetId boş ya da 64 karakterden uzun olamaz");
        }
        repository.save(new AdminAuditEntry(actorUserId, action, targetType, targetId,
                details == null ? null : new LinkedHashMap<>(details)));
    }

    private static void requireCode(String value, int maxLength, String name) {
        if (value == null || value.length() > maxLength || !CODE.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " büyük harfli sabit bir kod olmalı");
        }
    }
}
