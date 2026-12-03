package com.sarikaya.e_ticaret.audit.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.audit.entity.AdminAuditEntry;
import com.sarikaya.e_ticaret.audit.repository.AdminAuditRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Admin işlemleri kaydı: çağıranın transaction'ına katılır (işlem geri alınırsa kayıt da geri alınır),
 * kayıtlar yalnızca eklenir (veritabanı güncellemeyi ve silmeyi reddeder).
 * Kayıtlar silinemediği için test satırları geçici Testcontainers veritabanında kalır; her test kendi
 * benzersiz hedef id'siyle sorgular.
 */
@IntegrationTest
class AdminAuditTest {
    private static final long ACTOR = 900_001L;

    @Autowired private AdminAudit audit;
    @Autowired private AdminAuditRepository repository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;
    private String target;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        target = UUID.randomUUID().toString();
    }

    @Test
    void committedRecordIsStoredWithDetails() {
        tx.executeWithoutResult(s -> audit.record(ACTOR, "REVIEW_HIDE", "REVIEW", target, Map.of("note", "Hakaret var")));

        List<AdminAuditEntry> entries = repository.findAllByTargetTypeAndTargetIdOrderByIdAsc("REVIEW", target);
        assertEquals(1, entries.size());
        AdminAuditEntry entry = entries.getFirst();
        assertEquals(ACTOR, entry.getActorUserId());
        assertEquals("REVIEW_HIDE", entry.getAction());
        assertEquals(Map.of("note", "Hakaret var"), entry.getDetails());
        assertNotNull(entry.getCreatedAt());
    }

    @Test
    void recordWithoutDetailsIsAllowed() {
        tx.executeWithoutResult(s -> audit.record(ACTOR, "REVIEW_RESTORE", "REVIEW", target, null));

        assertNull(repository.findAllByTargetTypeAndTargetIdOrderByIdAsc("REVIEW", target).getFirst().getDetails());
    }

    @Test
    void rolledBackOperationLeavesNoRecord() {
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> {
            audit.record(ACTOR, "REVIEW_PUBLISH", "REVIEW", target, null);
            throw new IllegalStateException("işlem başarısız");
        }));

        assertTrue(repository.findAllByTargetTypeAndTargetIdOrderByIdAsc("REVIEW", target).isEmpty());
    }

    @Test
    void recordingOutsideATransactionIsRefused() {
        assertThrows(IllegalTransactionStateException.class,
                () -> audit.record(ACTOR, "REVIEW_HIDE", "REVIEW", target, null));
        assertTrue(repository.findAllByTargetTypeAndTargetIdOrderByIdAsc("REVIEW", target).isEmpty());
    }

    @Test
    void databaseRefusesUpdateAndDelete() {
        tx.executeWithoutResult(s -> audit.record(ACTOR, "REVIEW_HIDE", "REVIEW", target, Map.of("note", "ilk")));

        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE admin_audit_log SET action = 'REVIEW_RESTORE' WHERE target_id = ?", target));
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "DELETE FROM admin_audit_log WHERE target_id = ?", target));
        assertEquals("REVIEW_HIDE",
                repository.findAllByTargetTypeAndTargetIdOrderByIdAsc("REVIEW", target).getFirst().getAction());
    }

    @Test
    void repositoryOffersNoDeleteMethods() {
        List<String> deletes = Arrays.stream(AdminAuditRepository.class.getMethods())
                .map(Method::getName)
                .filter(name -> name.startsWith("delete"))
                .toList();
        assertTrue(deletes.isEmpty(), deletes::toString);
    }

    @Test
    void actionAndTargetTypeMustBeConstantCodes() {
        assertThrows(IllegalArgumentException.class,
                () -> tx.executeWithoutResult(s -> audit.record(ACTOR, "", "REVIEW", target, null)));
        assertThrows(IllegalArgumentException.class,
                () -> tx.executeWithoutResult(s -> audit.record(ACTOR, "hide review", "REVIEW", target, null)));
        assertThrows(IllegalArgumentException.class,
                () -> tx.executeWithoutResult(s -> audit.record(ACTOR, "REVIEW_HIDE", null, target, null)));
        assertThrows(IllegalArgumentException.class,
                () -> tx.executeWithoutResult(s -> audit.record(ACTOR, "REVIEW_HIDE", "REVIEW", " ", null)));
        assertTrue(repository.findAllByTargetTypeAndTargetIdOrderByIdAsc("REVIEW", target).isEmpty());
    }
}
