package com.sarikaya.e_ticaret.audit.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;

/**
 * Bir admin işleminin kaydı (tablo: admin_audit_log). Yalnızca eklenir: entity @Immutable, veritabanı da
 * güncellemeyi ve silmeyi tetikleyiciyle reddeder.
 * <p>
 * actor_user_id kasıtlı olarak yabancı anahtar değildir: kullanıcı satırı silinse bile kayıt kalır.
 * details'e yorum metni ve kişisel veri yazılmaz (bkz. AdminAudit).
 */
@Entity
@Table(name = "admin_audit_log")
@Immutable
@Getter @NoArgsConstructor
public class AdminAuditEntry {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long actorUserId;

    @Column(nullable = false, length = 60)
    private String action;

    @Column(nullable = false, length = 40)
    private String targetType;

    @Column(nullable = false, length = 64)
    private String targetId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private Map<String, Object> details;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    public AdminAuditEntry(Long actorUserId, String action, String targetType, String targetId,
                           Map<String, Object> details) {
        this.actorUserId = actorUserId;
        this.action = action;
        this.targetType = targetType;
        this.targetId = targetId;
        this.details = details;
    }
}
