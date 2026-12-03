package com.sarikaya.e_ticaret.audit.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * QA: admin_audit_log gerçekten yalnızca eklenir mi (kriter 45). Satır tetikleyicisi UPDATE/DELETE'i
 * engelliyor; burada satır tetikleyicisinin kapsamadığı yollar denenir. Deneme her zaman geri alınan bir
 * transaction içinde yapılır: hata varsa bile paylaşılan test veritabanındaki kayıtlar silinmez.
 */
@IntegrationTest
class AdminAuditQaTest {
    private static final long ACTOR = 900_002L;

    @Autowired private AdminAudit audit;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;
    private String target;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        target = UUID.randomUUID().toString();
        tx.executeWithoutResult(s -> audit.record(ACTOR, "REVIEW_HIDE", "REVIEW", target, Map.of("note", "qa")));
    }

    /**
     * QA-HATA: TRUNCATE satır tetikleyicisini (FOR EACH ROW) çalıştırmaz; tüm kayıt tek komutla silinebiliyor.
     * BEFORE TRUNCATE ... FOR EACH STATEMENT tetikleyicisi gerekiyor.
     */
    @Test
    void truncateIsRefused() {
        AtomicReference<Throwable> refused = new AtomicReference<>();
        tx.executeWithoutResult(status -> {
            try {
                jdbc.execute("TRUNCATE admin_audit_log");
            } catch (DataAccessException e) {
                refused.set(e);
            }
            status.setRollbackOnly(); // TRUNCATE başarılı olsa bile kayıtlar geri gelir
        });
        assertEquals(1, count(), "kayıt yerinde olmalı");
        assertNotNull(refused.get(), "TRUNCATE admin_audit_log reddedilmeliydi");
    }

    @Test
    void updateThatChangesNothingAndDeleteOfMissingRowAreStillRefusedOrHarmless() {
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE admin_audit_log SET details = details WHERE target_id = ?", target));
        assertEquals(0, jdbc.update("DELETE FROM admin_audit_log WHERE target_id = 'yok-" + target + "'"));
        assertEquals(1, count());
    }

    @Test
    void auditWrittenInsideAFailingAdminOperationDisappearsWithIt() {
        String other = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> {
            audit.record(ACTOR, "REVIEW_HIDE", "REVIEW", other, null);
            throw new IllegalStateException("işlem sonradan çöktü");
        }));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM admin_audit_log WHERE target_id = ?", Integer.class, other));
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM admin_audit_log WHERE target_id = ?", Integer.class, target);
    }
}
