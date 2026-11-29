package com.sarikaya.e_ticaret.payment.entity;

import com.sarikaya.e_ticaret.order.entity.Order;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Entity
@Table(name = "payments")
@Getter
@Setter
@NoArgsConstructor
public class Payment {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", nullable = false, unique = true)
    private Order order;

    @Column(unique = true)
    private String token;

    /**
     * Kaydın baktığı deneme: PAID/REVIEW/REFUNDED'da siparişe sayılan deneme (iade bununla yapılır),
     * PENDING'de backend'in başlattığı güncel deneme.
     */
    @Column(unique = true)
    private UUID attemptId;

    /**
     * Backend'in bu sipariş için en son başlattığı deneme (V20). attemptId başka denemenin parası
     * sayıldığı için değişse de bu değişmez; sipariş beklemeye dönünce kayıt bu denemeye döner.
     * Boşsa (V20 öncesi satır, testte elle kurulan kayıt) ilk uzlaştırmada attemptId ile doldurulur.
     */
    private UUID startedAttemptId;

    /**
     * Siparişin denemelerinin son bilinen sonuçları (V20). Olay sırası artık buradaki satırlarda,
     * deneme başına tutulur.
     */
    @OneToMany(mappedBy = "payment", cascade = CascadeType.ALL)
    private List<PaymentAttemptOutcome> attemptOutcomes = new ArrayList<>();

    /**
     * V19 alanı; karar için KULLANILMAZ. Yalnız iki amaçla tutulur: (1) V20 öncesinden kalan satırda
     * denemenin tablo satırı yoksa ilk satır bu sırayla tohumlanır (eski olay yine eski sayılır);
     * (2) bilgi amaçlı, kaydın baktığı denemenin tablodaki son sırası buraya da yazılır.
     */
    private Long lastEventSequence;

    /** V19 alanı; lastEventSequence'in ait olduğu deneme. Aynı şekilde yalnız tohumlama ve bilgi içindir. */
    private UUID lastEventAttemptId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private PaymentStatus status = PaymentStatus.PENDING;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    /**
     * Stok rezervasyonu süresinin başladığı an. Sipariş açılınca başlar, ödeme reddedilince yeniden
     * başlar: ret geç gelse bile (ör. 10 dk süren doğrulama) müşteri tekrar deneyebilir.
     */
    @Column(nullable = false)
    private Instant reservationStartedAt = createdAt;

    /**
     * Kuyrukla giden 2D isteğinin son bilinen durumu (olaylardan güncellenir): REQUESTED, SUCCEEDED,
     * FAILED, VERIFYING. Boşsa ödeme kuyruksuz yoldan (3D) yapılıyordur.
     */
    @Column(length = 30)
    private String lastAttemptStatus;

    /** Başarısız denemenin kullanıcıya gösterilecek sebebi (ör. "Kart limiti yetersiz"). */
    @Column(length = 500)
    private String failureReason;

    /** iyzico-service bu andan sonra gelen 2D isteğini iyzico'ya göndermez. */
    private Instant chargeDeadline;

    /**
     * Backend yeni bir deneme başlattı: kayıt o denemeye bakar ve "en son başlatılan" o olur. Önceki
     * denemenin sonucu (kuyrukla giden 2D'nin lastAttemptStatus'u, ret sebebi) yeni denemeye taşınmaz;
     * kuyrukla giden 2D bunları başlatırken yeniden yazar (REQUESTED).
     */
    public void startAttempt(UUID attempt) {
        this.attemptId = attempt;
        this.startedAttemptId = attempt;
        this.lastAttemptStatus = null;
        this.failureReason = null;
    }

    public Optional<PaymentAttemptOutcome> outcome(UUID attempt) {
        return attemptOutcomes.stream().filter(o -> o.getAttemptId().equals(attempt)).findFirst();
    }

    /** Denemenin satırını döner; yoksa verilen durumla (henüz kaydedilmemiş) yeni satır ekler. */
    public PaymentAttemptOutcome outcomeOrNew(UUID attempt, String status, Instant now) {
        return outcome(attempt).orElseGet(() -> {
            PaymentAttemptOutcome created = new PaymentAttemptOutcome();
            created.setAttemptId(attempt);
            created.setPayment(this);
            created.setOrderId(order == null ? null : order.getId());
            created.setStatus(status);
            created.setUpdatedAt(now);
            attemptOutcomes.add(created);
            return created;
        });
    }
}
