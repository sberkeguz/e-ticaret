package com.sarikaya.e_ticaret.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Bir ödeme denemesinin son bilinen sonucu (tablo: V20). Siparişin her denemesi ayrı satırdır; ödeme
 * kaydı (Payment) bunlardan hangisinin siparişe sayıldığını PaymentAttemptReconciliation ile belirler.
 * Satırlar yalnızca ödeme satırı kilitliyken (findByOrderIdForUpdate / findByAttemptIdForUpdate)
 * değiştirilir ve Payment üzerinden (cascade) yazılır.
 */
@Entity
@Table(name = "payment_attempt_outcomes")
@Getter
@Setter
@NoArgsConstructor
public class PaymentAttemptOutcome {
    @Id
    private UUID attemptId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_id", nullable = false)
    private Payment payment;

    @Column(nullable = false)
    private Long orderId;

    /** SUCCEEDED | VERIFYING | FAILED | EXTRA_CHARGED (bkz. PaymentAttemptReconciliation). */
    @Column(nullable = false, length = 20)
    private String status;

    /** En çok 255: tohumlamada payments.token (VARCHAR(255)) buraya kopyalanır (V22). */
    @Column(length = 255)
    private String iyzicoPaymentId;

    @Column(precision = 12, scale = 2)
    private BigDecimal amount;

    /**
     * iyzico-service bu deneme için en az bir kez EXTRA_CHARGED ("para çekildi, sayılamaz") bildirdi.
     * Kalıcıdır: deneme sonradan VERIFYING/SUCCEEDED'e geçebilir, ama ardından FAILED gelirse durum
     * FAILED değil EXTRA_CHARGED olur (para çekildi bilgisi silinmez).
     */
    @Column(nullable = false)
    private boolean extraCharged;

    /**
     * iyzico-service bu deneme için en az bir kez VERIFYING ("para çekilmiş olabilir") bildirdi (V22).
     * Kalıcıdır ve teslim sırasından bağımsız yazılır (sırası eski VERIFYING olayı da yazar). Deneme
     * sonradan FAILED olsa da sayılmadıkça admin uyarısı olur (bkz. PaymentAttemptReconciliation.Attempt).
     */
    @Column(nullable = false)
    private boolean verifyingReported;

    /** Bu denemenin işlenen en yüksek olay sırası; yalnız aynı denemenin olaylarıyla karşılaştırılır. */
    private Long lastSequence;

    /**
     * Bu deneme için uyarı durumu: true = uyarı açıldı, false = deneme siparişe sayıldı ve açık uyarısı
     * kapatıldı, null = bilinmiyor (satır yeni; bu tablodan önce açılmış bir uyarı olabilir).
     */
    private Boolean alerted;

    @Column(nullable = false)
    private Instant updatedAt;

    /** Denemenin parası en az bir kez "çekildi" ya da "çekilmiş olabilir" bildirildi. */
    public boolean mayHaveCharged() {
        return extraCharged || verifyingReported;
    }
}
