package com.sarikaya.e_ticaret.audit.repository;

import com.sarikaya.e_ticaret.audit.entity.AdminAuditEntry;
import org.springframework.data.repository.Repository;

import java.util.List;

/**
 * Admin işlem kaydı deposu. Kasıtlı olarak JpaRepository değil: yalnızca ekleme ve okuma var, silme yok.
 * Yazmak için doğrudan değil, AdminAudit.record kullanılır.
 */
public interface AdminAuditRepository extends Repository<AdminAuditEntry, Long> {
    AdminAuditEntry save(AdminAuditEntry entry);

    List<AdminAuditEntry> findAllByTargetTypeAndTargetIdOrderByIdAsc(String targetType, String targetId);
}
