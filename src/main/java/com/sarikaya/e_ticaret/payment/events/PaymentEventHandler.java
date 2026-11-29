package com.sarikaya.e_ticaret.payment.events;

import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.payment.alerts.ExtraPaymentAlerts;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlert;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentAttemptOutcome;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation;
import com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation.Decision;
import com.sarikaya.e_ticaret.payment.service.PaymentResultWaiters;
import com.sarikaya.e_ticaret.payment.service.PaymentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation.EXTRA_CHARGED;
import static com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation.FAILED;
import static com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation.SUCCEEDED;
import static com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation.VERIFYING;

/**
 * iyzico-service'in ödeme olaylarını işler. Her olay iki adımda, tek işlemde ve ödeme satırı kilitliyken
 * (kilit sırası: ödeme → sipariş; gönderinin varlığı yalnız okunur, gönderi açan da önce ödeme satırını
 * kilitlediği için cevap işlem boyunca değişmez) uygulanır:
 *  1. Denemenin sonucu payment_attempt_outcomes'a yazılır. Aynı denemenin daha eski (ya da aynı) sıralı
 *     olayı yok sayılır; sıra yalnız aynı denemenin olaylarıyla karşılaştırılır.
 *  2. Siparişin tüm deneme sonuçlarından PaymentAttemptReconciliation karar verir (olay sırasından
 *     bağımsız): hangi deneme siparişe sayılır (PAID/REVIEW/PENDING) ve hangi denemeler admin uyarısıdır.
 * Böylece kayıt denemeden denemeye geçse de yerinden edilen denemenin parası hiçbir sırada kaybolmaz.
 * Kargo gönderisi olan siparişte karar kaydı başka bir duruma geçirecekse kayıt ve sipariş olduğu gibi
 * kalır (PaymentAttemptReconciliation.keep); sipariş durumu geri alınmaz, sayılmayan para uyarı olur.
 * Para otomatik iade edilmez.
 */
@Service
public class PaymentEventHandler {
    private static final Logger log = LoggerFactory.getLogger(PaymentEventHandler.class);

    static final Duration ORPHAN_AFTER = Duration.ofMinutes(2);

    private final PaymentResultWaiters waiters;
    private final ProcessedMessages processed;
    private final PaymentRepository payments;
    private final PaymentService paymentService;
    private final ExtraPaymentAlerts extraPayments;
    private final Clock clock;

    @Autowired
    public PaymentEventHandler(ProcessedMessages processed, PaymentRepository payments,
                               PaymentService paymentService, ExtraPaymentAlerts extraPayments,
                               PaymentResultWaiters waiters) {
        this(processed, payments, paymentService, extraPayments, waiters, Clock.systemUTC());
    }

    PaymentEventHandler(ProcessedMessages processed, PaymentRepository payments,
                        PaymentService paymentService, ExtraPaymentAlerts extraPayments,
                        PaymentResultWaiters waiters, Clock clock) {
        this.waiters = waiters;
        this.processed = processed;
        this.payments = payments;
        this.paymentService = paymentService;
        this.extraPayments = extraPayments;
        this.clock = clock;
    }

    /** Bu sürümün işlediği deneme durumları. */
    private static final Set<String> KNOWN_STATUSES =
            Set.of(SUCCEEDED, VERIFYING, EXTRA_CHARGED, FAILED, "REFUNDED");

    @Transactional
    public void handle(String messageId, PaymentEvent event) {
        String status = event.data().status();
        if (!KNOWN_STATUSES.contains(status)) {
            // Tanınmayan durum para izi taşıyabilir: işlenmiş sayılmaz (processed_messages'a yazılmaz),
            // tekrar denenmeden DLQ'ya gider. Metinde yalnız durum (kısaltılmış) ve mesaj numarası vardır.
            String shown = status.length() <= 40 ? status : status.substring(0, 40) + "...";
            throw PaymentEventException.deadLetter("Tanınmayan ödeme durumu '" + shown + "' (mesaj " + messageId + ").");
        }
        if (!processed.markProcessed(messageId, event.type())) {
            log.info("Mesaj {} daha önce işlenmiş, atlandı", messageId);
            return;
        }
        PaymentEvent.Data data = event.data();
        // "Ödemeniz işleniyor..." ekranında bekleyen varsa, bu işlem kaydedilince cevabını alır.
        waiters.wakeAfterCommit(data.orderId());
        switch (data.status()) {
            // EXTRA_CHARGED (PaymentExtraCharged): para çekildi ama siparişe sayılamaz.
            case SUCCEEDED, VERIFYING, EXTRA_CHARGED -> applyMoneyTaken(event, data);
            // Para çekilmedi. Sipariş yoksa (2D ret: sipariş işlemi geri alındı) yapılacak bir şey yok.
            case FAILED -> payments.findByOrderIdForUpdate(data.orderId())
                    .ifPresent(payment -> reconcile(event, data, payment));
            // İadeyi admin iptali başlatır ve siparişi o anda günceller; olay yalnızca bilgi.
            case "REFUNDED" -> log.debug("Sipariş {} iade edildi", data.orderId());
            // KNOWN_STATUSES dışı durum yukarıda DLQ'ya gönderildi; buraya gelinmez.
            default -> throw new IllegalStateException("KNOWN_STATUSES ile switch uyuşmuyor");
        }
    }

    /** Para çekildi (SUCCEEDED), çekilmiş olabilir (VERIFYING) ya da çekildi ama sayılamaz (EXTRA_CHARGED). */
    private void applyMoneyTaken(PaymentEvent event, PaymentEvent.Data data) {
        Optional<Payment> found = payments.findByOrderIdForUpdate(data.orderId());
        if (found.isEmpty()) {
            if (isYoungerThan(event, ORPHAN_AFTER)) {
                // Büyük ihtimalle sipariş işlemi daha bitmedi. Biraz sonra tekrar dene.
                throw PaymentEventException.retryLater("Sipariş " + data.orderId() + " henüz görünmüyor.");
            }
            extraPayments.record(data, PaymentAlert.Kind.ORPHAN_PAYMENT,
                    "Sipariş " + data.orderId() + " bulunamadı ama ödeme alındı.");
            return;
        }
        reconcile(event, data, found.get());
    }

    private void reconcile(PaymentEvent event, PaymentEvent.Data data, Payment payment) {
        Instant now = clock.instant();
        if (payment.getStartedAttemptId() == null) {
            payment.setStartedAttemptId(payment.getAttemptId());
        }
        seedCurrentAttempt(payment, now);
        if (!recordOutcome(event, data, payment, now)) {
            log.info("Sipariş {} deneme {} için eski olay (sıra {}) atlandı", data.orderId(), data.attemptId(), event.sequence());
            return;
        }

        PaymentStatus before = payment.getStatus();
        UUID started = payment.getStartedAttemptId();
        List<PaymentAttemptReconciliation.Attempt> attempts = payment.getAttemptOutcomes().stream()
                .map(o -> new PaymentAttemptReconciliation.Attempt(o.getAttemptId(), o.getStatus(), o.getLastSequence(), o.mayHaveCharged()))
                .toList();
        Decision decision = PaymentAttemptReconciliation.decide(before, payment.getAttemptId(), started, attempts);
        // Kargoya verilmiş siparişin durumu uzlaştırmayla asla geri alınmaz: kayıt başka bir duruma geçecekse
        // kayıt da sipariş de olduğu gibi kalır; sayılmayan para çekilmiş denemeler uyarıyla bildirilir.
        boolean shipped = decision.status() != before && payments.hasShipment(data.orderId());
        if (shipped) {
            log.warn("Sipariş {} kargoya verilmiş: ödeme kaydı {} → {} geçmedi, sipariş durumu değiştirilmedi",
                    data.orderId(), before, decision.status());
            decision = PaymentAttemptReconciliation.keep(before, payment.getAttemptId(), attempts);
        }
        applyDecision(decision, before, payment, data, now);
        applyAlerts(decision, payment, data, shipped);

        if (FAILED.equals(data.status()) && payment.getStatus() == PaymentStatus.PENDING) {
            boolean startedAttemptFailed = data.attemptId().equals(started);
            if (startedAttemptFailed && payment.getLastAttemptStatus() != null) {
                // Kuyrukla giden 2D isteği reddedildi: ekran "reddedildi: sebep" gösterir.
                payment.setLastAttemptStatus(FAILED);
                payment.setFailureReason(data.failureReason());
            }
            if (startedAttemptFailed || before == PaymentStatus.REVIEW) {
                // Ret ne kadar geç gelirse gelsin müşteriye tekrar denemek için tam süre verilir.
                payment.setReservationStartedAt(now);
            }
            log.info("Sipariş {} deneme {} başarısız: {}", data.orderId(), data.attemptId(), data.failureReason());
        }
        mirrorLegacySequence(payment);
    }

    /**
     * V20 öncesinden kalan (ya da senkron yolla sonuçlanıp henüz satırı olmayan) kaydın baktığı deneme
     * için satır, kaydın kendi durumundan çıkarılır: PAID/REFUNDED → SUCCEEDED, REVIEW → VERIFYING,
     * PENDING ve bu denemeye ait eski bir sıra varsa → FAILED (son işlenen olay siparişi beklemede
     * bıraktıysa para çekilmemiştir). Sıra V19 alanından alınır; böylece eski olay yine eski sayılır.
     */
    private static void seedCurrentAttempt(Payment payment, Instant now) {
        UUID current = payment.getAttemptId();
        if (current == null || payment.outcome(current).isPresent()) {
            return;
        }
        Long legacySequence = payment.getLastEventSequence() != null
                && (payment.getLastEventAttemptId() == null || current.equals(payment.getLastEventAttemptId()))
                ? payment.getLastEventSequence() : null;
        String status = switch (payment.getStatus()) {
            case PAID, REFUNDED -> SUCCEEDED;
            case REVIEW -> VERIFYING;
            case PENDING -> legacySequence != null ? FAILED : null;
            default -> null;
        };
        if (status == null) {
            return;
        }
        PaymentAttemptOutcome seeded = payment.outcomeOrNew(current, status, now);
        seeded.setLastSequence(legacySequence);
        seeded.setVerifyingReported(VERIFYING.equals(status));
        seeded.setIyzicoPaymentId(payment.getToken());
        if (payment.getOrder() != null) {
            seeded.setAmount(payment.getOrder().getTotal());
        }
    }

    /**
     * Olayı denemenin satırına işler; değişiklik yoksa (aynı denemenin eski ya da aynı sıralı olayı) false.
     * Daha yeni sıralı olay durumu günceller (EXTRA_CHARGED → VERIFYING/SUCCEEDED dahil), şu istisnalarla:
     *  - "Para çekildi / çekilmiş olabilir" bilgisi teslim sırasından bağımsız olarak kalıcıdır:
     *    EXTRA_CHARGED extraCharged'ı, VERIFYING verifyingReported'ı koyar. Sırası eski olsa bile bu bayrak
     *    yazılır (durum geri çekilmez); bayrak yeni konduysa olay işlenmiş sayılır ve uzlaştırma yeniden çalışır.
     *    extraCharged'lı denemenin FAILED durumu EXTRA_CHARGED olur (PaymentAttemptReconciliation.next).
     *  - SUCCEEDED yalnız EXTRA_CHARGED ile değişir (iade ayrı REFUNDED olayıdır; para çekildiği
     *    kesinleşen denemenin sonucu VERIFYING/FAILED ile geri alınmaz).
     */
    private static boolean recordOutcome(PaymentEvent event, PaymentEvent.Data data, Payment payment, Instant now) {
        Optional<PaymentAttemptOutcome> existing = payment.outcome(data.attemptId());
        boolean extra = EXTRA_CHARGED.equals(data.status());
        boolean verifying = VERIFYING.equals(data.status());
        PaymentAttemptOutcome outcome;
        if (existing.isEmpty()) {
            outcome = payment.outcomeOrNew(data.attemptId(), data.status(), now);
            outcome.setLastSequence(event.sequence());
        } else {
            outcome = existing.get();
            boolean older = event.sequence() != null && outcome.getLastSequence() != null
                    && event.sequence() <= outcome.getLastSequence();
            if (older) {
                // SUCCEEDED denemede VERIFYING bayrağı bir şey değiştirmez (SUCCEEDED yalnız EXTRA_CHARGED'a
                // dönebilir, o da para çekilmiş sayılır); eski VERIFYING orada eskisi gibi atlanır.
                boolean newFlag = (extra && !outcome.isExtraCharged())
                        || (verifying && !outcome.isVerifyingReported() && !SUCCEEDED.equals(outcome.getStatus()));
                if (!newFlag) {
                    return false;
                }
                // Sırası eski: durum geri çekilmez, yalnız kalıcı bayrak yazılır (aşağıda) ve durum ona göre birleşir.
                setFlags(outcome, extra, verifying);
                outcome.setStatus(PaymentAttemptReconciliation.next(outcome.getStatus(), outcome.isExtraCharged(), outcome.getStatus()));
                if (outcome.getIyzicoPaymentId() == null) {
                    // Çekilen paranın iyzico numarası (uyarıda gerekir); daha yeni bilgi varsa ezilmez.
                    outcome.setIyzicoPaymentId(data.iyzicoPaymentId());
                }
                outcome.setUpdatedAt(now);
                return true;
            }
            if (event.sequence() != null) {
                outcome.setLastSequence(event.sequence());
            }
            outcome.setStatus(PaymentAttemptReconciliation.next(outcome.getStatus(), outcome.isExtraCharged() || extra, data.status()));
        }
        setFlags(outcome, extra, verifying);
        if (data.iyzicoPaymentId() != null) {
            outcome.setIyzicoPaymentId(data.iyzicoPaymentId());
        }
        if (data.amount() != null) {
            outcome.setAmount(data.amount());
        }
        outcome.setUpdatedAt(now);
        return true;
    }

    private static void setFlags(PaymentAttemptOutcome outcome, boolean extra, boolean verifying) {
        if (extra) {
            outcome.setExtraCharged(true);
        }
        if (verifying) {
            outcome.setVerifyingReported(true);
        }
    }

    private void applyDecision(Decision decision, PaymentStatus before, Payment payment,
                               PaymentEvent.Data data, Instant now) {
        UUID previousAttempt = payment.getAttemptId();
        if (decision.status() == before && Objects.equals(decision.attemptId(), previousAttempt)) {
            return;
        }
        payment.setAttemptId(decision.attemptId());
        if (decision.status() == PaymentStatus.PAID || decision.status() == PaymentStatus.REVIEW) {
            payment.outcome(decision.attemptId())
                    .map(PaymentAttemptOutcome::getIyzicoPaymentId)
                    .ifPresent(payment::setToken);
            if (decision.status() != before) {
                String startedAttemptStatus = payment.getLastAttemptStatus();
                paymentService.applyAttemptResult(payment, payment.getOrder(),
                        decision.status() == PaymentStatus.PAID ? SUCCEEDED : VERIFYING);
                keepStartedAttemptStatus(payment, startedAttemptStatus);
            }
            log.info("Sipariş {} ödeme kaydı: {} → {} (deneme {} → {})", data.orderId(), before,
                    decision.status(), previousAttempt, decision.attemptId());
        } else if (decision.status() == PaymentStatus.PENDING) {
            // Para çekilmiş/çekilmiş olabilecek deneme kalmadı: sipariş beklemeye döner, tekrar ödenebilir.
            payment.setStatus(PaymentStatus.PENDING);
            payment.getOrder().setStatus(OrderStatus.PAYMENT_PENDING);
            if (before == PaymentStatus.REVIEW) {
                payment.setFailureReason(data.failureReason());
                payment.setReservationStartedAt(now);
                log.info("Sipariş {} incelemeden çıktı: para çekilmedi ({})", data.orderId(), data.failureReason());
            }
        }
    }

    /**
     * lastAttemptStatus kuyrukla giden 2D isteğinin (backend'in başlattığı denemenin) durumudur.
     * applyAttemptResult onu sayılan denemenin durumuyla yazar; sayılan deneme başlatılan değilse,
     * başlatılan denemenin bilinen durumu (yoksa önceki değer) geri yazılır.
     */
    private static void keepStartedAttemptStatus(Payment payment, String before) {
        UUID started = payment.getStartedAttemptId();
        if (before == null || started == null || started.equals(payment.getAttemptId())) {
            return;
        }
        payment.setLastAttemptStatus(payment.outcome(started).map(PaymentAttemptOutcome::getStatus).orElse(before));
    }

    /**
     * Uyarılar karara göre açılır/kapatılır. Her deneme için en çok bir kez yazılır (satırdaki alerted
     * işareti); sayılan denemenin uyarısı varsa sistem kapatır. alerted=null (bilinmiyor) olan satırda
     * ExtraPaymentAlerts yine de var olan uyarıyı kontrol eder, ikinci uyarı yazılmaz.
     */
    private void applyAlerts(Decision decision, Payment payment, PaymentEvent.Data data, boolean shipped) {
        for (Map.Entry<UUID, PaymentAlert.Kind> alert : decision.alerts().entrySet()) {
            PaymentAttemptOutcome outcome = payment.outcome(alert.getKey()).orElseThrow();
            if (Boolean.TRUE.equals(outcome.getAlerted())) {
                continue;
            }
            PaymentEvent.Data alertData = alert.getKey().equals(data.attemptId()) ? data
                    : new PaymentEvent.Data(outcome.getAttemptId(), data.orderId(), outcome.getStatus(),
                    outcome.getAmount(), null, null, outcome.getIyzicoPaymentId(), null);
            String why = message(alert.getValue(), outcome.getStatus(), payment, data);
            extraPayments.record(alertData, alert.getValue(), shipped
                    ? why + " Sipariş kargoya verildiği için sipariş ve ödeme kaydının durumu değiştirilmedi."
                    : why);
            outcome.setAlerted(true);
        }
        boolean counted = decision.status() == PaymentStatus.PAID || decision.status() == PaymentStatus.REVIEW;
        if (counted) {
            payment.outcome(decision.attemptId())
                    .filter(outcome -> !Boolean.FALSE.equals(outcome.getAlerted()))
                    .ifPresent(outcome -> {
                        extraPayments.resolveCounted(outcome.getAttemptId(), data.orderId());
                        outcome.setAlerted(false);
                    });
        }
    }

    private static String message(PaymentAlert.Kind kind, String attemptStatus, Payment payment, PaymentEvent.Data data) {
        String order = "Sipariş " + data.orderId();
        if (FAILED.equals(attemptStatus)) {
            // Bir kez "para çekilmiş olabilir" bildirilmiş, sonra başarısız sayılmış deneme (Attempt.mayHaveCharged).
            return order + " için bir deneme doğrulanırken sonradan başarısız bildirildi; iyzico'da para"
                    + " çekilmediğini kontrol edin.";
        }
        if (kind == PaymentAlert.Kind.LATE_PAYMENT) {
            return order + " " + payment.getStatus() + " durumundayken ödeme geldi"
                    + (VERIFYING.equals(attemptStatus) ? " (doğrulanıyor, para çekilmiş olabilir)." : ".");
        }
        return switch (attemptStatus) {
            case VERIFYING -> order + " için başka bir denemeden de para çekilmiş olabilir (doğrulanıyor)."
                    + " Hangi ödemenin siparişe sayıldığını kontrol edin.";
            case EXTRA_CHARGED -> order + " için siparişe sayılamayan ek bir ödeme alındı.";
            default -> order + " zaten ödenmişken ikinci bir ödeme alındı.";
        };
    }

    /** V19 alanları yalnız bilgi amaçlı: kaydın baktığı denemenin tablodaki son sırası. Karar için okunmaz. */
    private static void mirrorLegacySequence(Payment payment) {
        if (payment.getAttemptId() == null) {
            return;
        }
        payment.outcome(payment.getAttemptId())
                .filter(outcome -> outcome.getLastSequence() != null)
                .ifPresent(outcome -> {
                    payment.setLastEventSequence(outcome.getLastSequence());
                    payment.setLastEventAttemptId(outcome.getAttemptId());
                });
    }

    private boolean isYoungerThan(PaymentEvent event, Duration age) {
        try {
            Instant occurredAt = Instant.parse(event.occurredAt());
            return occurredAt.isAfter(clock.instant().minus(age));
        } catch (DateTimeParseException | NullPointerException unknownTime) {
            return false;
        }
    }
}
