package com.sarikaya.e_ticaret.payment.alerts;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Uyarı satırını değiştiren her yol satırı kilitli okur; böylece admin kapatması ile sistemin otomatik
 * kapatması/yeniden açması birbirinin yazmasını ezmez. Kilit sırası: olay işleyicisi önce ödeme satırını,
 * sonra uyarı satırını kilitler; admin yalnız uyarı satırını kilitler ve başka kilit beklemez (döngü yok).
 */
public interface PaymentAlertRepository extends JpaRepository<PaymentAlert, Long> {
    List<PaymentAlert> findTop50ByResolvedAtIsNullOrderByCreatedAtDesc();

    long countByResolvedAtIsNull();

    List<PaymentAlert> findTop50ByOrderByCreatedAtDesc();

    boolean existsByAttemptId(UUID attemptId);

    /** Denemenin uyarısı, kilitli (çağıranın işleminde; ExtraPaymentAlerts kullanır). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PaymentAlert> findByAttemptId(UUID attemptId);

    /** Admin kapatması için kilitli okuma. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from PaymentAlert a where a.id = :id")
    Optional<PaymentAlert> findByIdForUpdate(@Param("id") Long id);
}
