package com.sarikaya.e_ticaret.payment.alerts;

import com.sarikaya.e_ticaret.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Admin "çözüldü" işareti ile olay işleyicisinin otomatik kapatması aynı anda gelir. Sistem uyarıyı
 * kapatırken (autoResolved=true) admin'in eski okumayla yaptığı yazma bunu ezmemeli: ezerse uyarı
 * "admin kapattı" sayılır ve deneme sonradan sayılmaz olunca yeniden açılmaz (para izi kaybolur).
 * Gerçek veritabanı, iki ayrı işlem.
 */
@IntegrationTest
class AdminPaymentAlertResolveRaceTest {
    @Autowired private PaymentAlertRepository alerts;
    @Autowired private ExtraPaymentAlerts extraPayments;
    @Autowired private AdminPaymentAlertController controller;
    @Autowired private PlatformTransactionManager transactionManager;

    private PaymentAlert alert;

    @BeforeEach
    void setUp() {
        PaymentAlert open = new PaymentAlert();
        open.setKind(PaymentAlert.Kind.SECOND_PAYMENT);
        open.setOrderId(990_001L);
        open.setAttemptId(UUID.randomUUID());
        open.setAmount(new BigDecimal("10.00"));
        open.setRefunded(false);
        open.setMessage("yarış testi");
        alert = alerts.saveAndFlush(open);
    }

    @AfterEach
    void tearDown() {
        alerts.deleteById(alert.getId());
    }

    @Test
    void adminResolveWaitsForAndDoesNotOverwriteSystemAutoResolve() throws Exception {
        CountDownLatch systemWrote = new CountDownLatch(1);
        CountDownLatch releaseSystem = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var system = executor.submit(() -> tx.executeWithoutResult(status -> {
                extraPayments.resolveCounted(alert.getAttemptId(), alert.getOrderId());
                alerts.flush();   // satır güncellendi, işlem açık: satır kilidi tutuluyor
                systemWrote.countDown();
                await(releaseSystem);
            }));
            assertTrue(systemWrote.await(10, TimeUnit.SECONDS));

            var admin = executor.submit(() -> controller.resolve(alert.getId()));
            Thread.sleep(500);   // admin okuması/yazması sistem işlemi açıkken başlasın
            releaseSystem.countDown();

            system.get(10, TimeUnit.SECONDS);
            admin.get(10, TimeUnit.SECONDS);
        }

        PaymentAlert after = alerts.findById(alert.getId()).orElseThrow();
        assertTrue(after.isAutoResolved(), "sistemin otomatik kapatması admin yazmasıyla ezilmemeli");
        assertTrue(after.getResolvedAt() != null && after.getResolvedAt().isBefore(Instant.now().plusSeconds(1)));
    }

    @Test
    void adminResolveOfAnOpenAlertStillClosesItAsAdmin() {
        controller.resolve(alert.getId());

        PaymentAlert after = alerts.findById(alert.getId()).orElseThrow();
        assertTrue(after.getResolvedAt() != null);
        assertEquals(false, after.isAutoResolved());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("zaman aşımı");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
