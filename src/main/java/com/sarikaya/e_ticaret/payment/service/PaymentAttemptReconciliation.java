package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.payment.alerts.PaymentAlert.Kind;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Siparişin tüm ödeme denemelerinin son bilinen sonuçlarından ödeme kaydının ne olması gerektiğine
 * karar veren saf fonksiyon. Girdi bir kümedir; karar olayların hangi sırayla geldiğine bağlı değildir.
 *
 * Kurallar (sipariş açıkken: kayıt PENDING, REVIEW ya da PAID):
 *  1. Kayıt PAID ve baktığı deneme hâlâ SUCCEEDED ise o kalır (sayılmış para değiştirilmez).
 *  2. Değilse SUCCEEDED olan deneme sayılır → PAID. Birden çoksa ilk başarı (en küçük sıra numarası).
 *     Başka SUCCEEDED yoksa PAID kayıt yine de geri düşürülmez (kendi denemesinde PAID kalır).
 *  3. SUCCEEDED yoksa VERIFYING olan deneme incelemeye alınır → REVIEW. Backend'in en son başlattığı
 *     deneme VERIFYING ise o seçilir (eski sekmede geç ödenen form ek para sayılır), değilse en küçük sıra.
 *  4. Hiçbiri yoksa → PENDING; kayıt backend'in en son başlattığı denemeye döner (sipariş tekrar ödenebilir).
 * Sipariş kapalıysa (EXPIRED, CANCELLED, FAILED) kayıt değişmez ve para çekilmiş her deneme LATE_PAYMENT
 * uyarısıdır. REFUNDED kayıt kendi denemesinde kalır; diğer para çekilmiş denemeler SECOND_PAYMENT'tır.
 *
 * Değişmez: siparişe sayılmayan, parası çekilmiş ya da çekilmiş olabilecek (SUCCEEDED, VERIFYING,
 * EXTRA_CHARGED ya da bir kez bile VERIFYING/EXTRA_CHARGED bildirilmiş: Attempt.mayHaveCharged) her deneme
 * uyarılar listesinde yer alır; sayılan deneme yer almaz. Uyarı kümesi yalnız son duruma bağlıdır,
 * olayların teslim sırasına bağlı değildir.
 * EXTRA_CHARGED: iyzico-service "bu denemeden para çekildi ama siparişe sayılamaz" dedi; hiçbir zaman sayılmaz.
 */
public final class PaymentAttemptReconciliation {
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String VERIFYING = "VERIFYING";
    public static final String FAILED = "FAILED";
    public static final String EXTRA_CHARGED = "EXTRA_CHARGED";

    /** Parası çekilmiş ya da çekilmiş olabilecek deneme durumları. */
    private static final Set<String> MONEY = Set.of(SUCCEEDED, VERIFYING, EXTRA_CHARGED);

    private PaymentAttemptReconciliation() {
    }

    /**
     * Bir denemenin son bilinen sonucu. sequence: iyzico-service olay sıra numarası (bilinmiyorsa null).
     * mayHaveCharged: deneme en az bir kez VERIFYING ya da EXTRA_CHARGED bildirildi (kalıcı). Sonu FAILED
     * olsa da sayılmadıkça uyarıdır: iyzico-service VERIFYING → FAILED kararını iyzico'nun açık reddi
     * dışında "belirli süre kayıt yok" çıkarımıyla da verir, bu para çekilmediğinin kesin kanıtı değildir.
     * Bu bayrak denemenin siparişe sayılıp sayılmamasını değiştirmez (FAILED hiçbir zaman sayılmaz).
     */
    public record Attempt(UUID id, String status, Long sequence, boolean mayHaveCharged) {
        public Attempt(UUID id, String status, Long sequence) {
            this(id, status, sequence, false);
        }
    }

    /**
     * status: kaydın yeni durumu; attemptId: kaydın bakacağı deneme (PAID/REVIEW/REFUNDED'da siparişe
     * sayılan deneme); alerts: açık uyarısı olması gereken denemeler ve uyarı türü.
     */
    public record Decision(PaymentStatus status, UUID attemptId, Map<UUID, Kind> alerts) {
        public Decision {
            alerts = Map.copyOf(alerts);
        }

        /** Kaydın baktığı denemenin parası siparişe sayılıyor mu. */
        public boolean counts() {
            return status == PaymentStatus.PAID || status == PaymentStatus.REVIEW || status == PaymentStatus.REFUNDED;
        }
    }

    /** İlk başarı / ilk doğrulama: sıra numarası küçük olan; bilinmeyen sıra en önce, eşitlikte deneme numarası. */
    private static final Comparator<Attempt> FIRST = Comparator
            .comparing(Attempt::sequence, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(Attempt::id);

    /**
     * @param current        kaydın şu anki durumu
     * @param currentAttempt kaydın şu an baktığı deneme
     * @param startedAttempt backend'in en son başlattığı deneme (bilinmiyorsa null: currentAttempt kullanılır)
     * @param attempts       siparişin bilinen tüm deneme sonuçları
     */
    public static Decision decide(PaymentStatus current, UUID currentAttempt, UUID startedAttempt,
                                  Collection<Attempt> attempts) {
        UUID started = startedAttempt != null ? startedAttempt : currentAttempt;
        switch (current) {
            case EXPIRED, CANCELLED, FAILED -> {
                return new Decision(current, currentAttempt, alertsExcept(attempts, null, Kind.LATE_PAYMENT));
            }
            case REFUNDED -> {
                return new Decision(current, currentAttempt, alertsExcept(attempts, currentAttempt, Kind.SECOND_PAYMENT));
            }
            default -> {
                Decision open = decideOpen(current, currentAttempt, started, attempts);
                return new Decision(open.status(), open.attemptId(),
                        alertsExcept(attempts, open.counts() ? open.attemptId() : null, Kind.SECOND_PAYMENT));
            }
        }
    }

    /**
     * Aynı denemenin daha yeni sonucu geldiğinde denemenin yeni durumu:
     *  - "Para çekildi" bilgisi silinmez: en az bir kez EXTRA_CHARGED bildirilmiş (extraCharged) ya da şu an
     *    EXTRA_CHARGED olan denemeye FAILED gelirse durum EXTRA_CHARGED kalır.
     *  - SUCCEEDED yalnız EXTRA_CHARGED ile değişir (para çekildiği kesinleşen denemenin sonucu
     *    VERIFYING/FAILED ile geri alınmaz; iade ayrı REFUNDED olayıdır).
     *  - Diğer her durumda gelen sonuç geçerlidir (EXTRA_CHARGED → VERIFYING/SUCCEEDED dahil).
     */
    public static String next(String known, boolean extraCharged, String incoming) {
        if (FAILED.equals(incoming) && (extraCharged || EXTRA_CHARGED.equals(known))) {
            return EXTRA_CHARGED;
        }
        if (SUCCEEDED.equals(known) && !EXTRA_CHARGED.equals(incoming)) {
            return SUCCEEDED;
        }
        return incoming;
    }

    /**
     * Kaydı olduğu gibi bırakan karar (kargoya verilmiş sipariş: decide başka bir duruma geçmek istese de
     * kayıt ve sipariş değişmez). Kayıt PAID/REVIEW/REFUNDED ise kendi denemesi sayılmış kalır; parası
     * çekilmiş (ya da çekilmiş olabilecek) diğer her deneme uyarıdır: sipariş kapalıysa (EXPIRED,
     * CANCELLED, FAILED) LATE_PAYMENT, değilse SECOND_PAYMENT.
     */
    public static Decision keep(PaymentStatus current, UUID currentAttempt, Collection<Attempt> attempts) {
        boolean closed = current == PaymentStatus.EXPIRED || current == PaymentStatus.CANCELLED
                || current == PaymentStatus.FAILED;
        Decision kept = new Decision(current, currentAttempt, Map.of());
        return new Decision(current, currentAttempt, alertsExcept(attempts, kept.counts() ? currentAttempt : null,
                closed ? Kind.LATE_PAYMENT : Kind.SECOND_PAYMENT));
    }

    private static Decision decideOpen(PaymentStatus current, UUID currentAttempt, UUID started,
                                       Collection<Attempt> attempts) {
        if (current == PaymentStatus.PAID && hasStatus(attempts, currentAttempt, SUCCEEDED)) {
            return new Decision(PaymentStatus.PAID, currentAttempt, Map.of());
        }
        Optional<Attempt> success = attempts.stream().filter(a -> SUCCEEDED.equals(a.status())).min(FIRST);
        if (success.isPresent()) {
            return new Decision(PaymentStatus.PAID, success.get().id(), Map.of());
        }
        if (current == PaymentStatus.PAID) {
            // Sayılan denemenin sonucu artık SUCCEEDED değil ve başka başarı yok: sipariş (belki kargoda)
            // geri açılmaz, kayıt o denemede kalır. Diğer para çekilmiş denemeler yine uyarı olur.
            return new Decision(PaymentStatus.PAID, currentAttempt, Map.of());
        }
        if (hasStatus(attempts, started, VERIFYING)) {
            return new Decision(PaymentStatus.REVIEW, started, Map.of());
        }
        Optional<Attempt> verifying = attempts.stream().filter(a -> VERIFYING.equals(a.status())).min(FIRST);
        if (verifying.isPresent()) {
            return new Decision(PaymentStatus.REVIEW, verifying.get().id(), Map.of());
        }
        return new Decision(PaymentStatus.PENDING, started, Map.of());
    }

    private static boolean hasStatus(Collection<Attempt> attempts, UUID id, String status) {
        return id != null && attempts.stream().anyMatch(a -> id.equals(a.id()) && status.equals(a.status()));
    }

    private static Map<UUID, Kind> alertsExcept(Collection<Attempt> attempts, UUID counted, Kind kind) {
        Map<UUID, Kind> alerts = new HashMap<>();
        for (Attempt attempt : attempts) {
            if ((MONEY.contains(attempt.status()) || attempt.mayHaveCharged()) && !attempt.id().equals(counted)) {
                alerts.put(attempt.id(), kind);
            }
        }
        return alerts;
    }
}
