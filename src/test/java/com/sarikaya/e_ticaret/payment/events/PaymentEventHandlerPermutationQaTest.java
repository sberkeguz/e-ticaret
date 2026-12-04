package com.sarikaya.e_ticaret.payment.events;

import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.alerts.ExtraPaymentAlerts;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlert;
import com.sarikaya.e_ticaret.payment.alerts.PaymentAlertRepository;
import com.sarikaya.e_ticaret.payment.client.IyzicoServiceClient;
import com.sarikaya.e_ticaret.payment.entity.Payment;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.outbox.OutboxRelay;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.payment.service.PaymentResultWaiters;
import com.sarikaya.e_ticaret.payment.service.PaymentService;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * QA (2. tur): PaymentEventHandler için olay permütasyonları.
 *
 * Model: siparişin iki denemesi var, OLD (eski, örn. yerine yenisi gelmiş Ödeme Formu) ve NEW (backend
 * kaydının baktığı güncel deneme). iyzico-service her denemenin geçmişini sırayla yayınlar; sıra numarası
 * tüm denemeler için ortak, artan sayaçtır. iyzico-service "siparişte tek başarılı ödeme" kuralı
 * yüzünden iki denemenin ikisi birden SUCCEEDED bitemez; ikinci çekim VERIFYING'de kalır ve
 * (verify() tek-başarı indeksine takıldığı için) bir daha olay yayınlamaz.
 *
 * Her geçmiş çifti için: tüm yayın sıraları (interleaving) × tüm teslim sıraları (permütasyon) ×
 * {bir kez, işlenmiş mesaj kaydı temizlendikten sonra ikinci kez teslim}.
 *
 * Değişmezler (son durumda):
 *  I1 para kaybolmaz: sonu SUCCEEDED/VERIFYING olan (para çekilmiş olabilen) her deneme için ya kayıt o
 *     denemede PAID/REVIEW'dadır ya da o deneme için admin uyarısı vardır.
 *  I2 aynı para iki kez sayılmaz: siparişin PAID olarak saydığı deneme için ayrıca "fazladan ödeme"
 *     uyarısı açılmaz (admin onu iade ederse sipariş parasız kalır).
 *  I3 kayıt doğru denemede: PAID ise denemenin sonu SUCCEEDED'dır.
 */
class PaymentEventHandlerPermutationQaTest {
    private static final UUID OLD = UUID.fromString("0b6c1f7e-aaaa-4222-8333-944455566677");
    private static final UUID NEW = UUID.fromString("0b6c1f7e-bbbb-4222-8333-944455566677");

    /** iyzico-service tarafında gerçekleşebilen deneme geçmişleri (yayın sırasıyla). */
    private static final Map<String, List<String>> HISTORIES = Map.of(
            "S", List.of("SUCCEEDED"),
            "F", List.of("FAILED"),
            "V", List.of("VERIFYING"),                 // ikinci çekim: tek-başarı indeksine takıldı, VERIFYING'de kalır
            "VS", List.of("VERIFYING", "SUCCEEDED"),
            "VF", List.of("VERIFYING", "FAILED"),
            "FS", List.of("FAILED", "SUCCEEDED"),      // iptal edilen form geç ödendi
            "FV", List.of("FAILED", "VERIFYING"));     // iptal edilen form geç ödendi, sonuç belirsiz

    record Ev(UUID attempt, String status, long sequence) {
        String id() {
            return attempt.toString().substring(9, 13) + "-" + sequence;
        }
    }

    /**
     * Gerçekleşebilen çiftler. "Siparişte tek aktif deneme" (VERIFYING dahil) kuralı yüzünden NEW,
     * OLD FAILED olduktan sonra açılır: OLD'un ilk FAILED'ına kadarki olayları NEW'in her olayından
     * önce yayınlanır; OLD bundan sonra yalnız geç ödenen form olarak (FS/FV) para çekebilir.
     * İkisi birden SUCCEEDED bitemez (tek başarılı ödeme indeksi).
     */
    static Stream<Arguments> historyPairs() {
        List<Arguments> pairs = new ArrayList<>();
        for (String old : List.of("F", "VF", "FS", "FV")) {
            for (String neu : List.of("S", "F", "V", "VS", "VF")) {
                if (last(old).equals("SUCCEEDED") && last(neu).equals("SUCCEEDED")) {
                    continue;
                }
                pairs.add(Arguments.of(old, neu));
            }
        }
        return pairs.stream();
    }

    /** Olaylar yayınlandığı sırayla teslim edilir (kuyrukta yer değiştirme yok). */
    @ParameterizedTest(name = "sıralı teslim OLD={0} NEW={1}")
    @MethodSource("historyPairs")
    void inOrderDeliveryNeverLosesMoneyOrCountsItTwice(String oldHistory, String newHistory) {
        check(oldHistory, newHistory, false);
    }

    /** Teslim sırası karışık (yeniden kuyruğa alma, ölü mektup yeniden gönderimi). */
    @ParameterizedTest(name = "karışık teslim OLD={0} NEW={1}")
    @MethodSource("historyPairs")
    void noDeliveryOrderLosesMoneyOrCountsItTwice(String oldHistory, String newHistory) {
        check(oldHistory, newHistory, true);
    }

    private void check(String oldHistory, String newHistory, boolean reorder) {
        List<String> violations = new ArrayList<>();
        for (List<Ev> emitted : interleavings(oldHistory, newHistory)) {
            for (List<Ev> delivered : reorder ? permutations(emitted) : List.of(emitted)) {
                for (boolean redeliver : List.of(false, true)) {
                    String problem = run(delivered, redeliver, oldHistory, newHistory);
                    if (problem != null) {
                        violations.add(problem);
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), violations.size() + " ihlal; ilk 5:\n  "
                + String.join("\n  ", violations.subList(0, Math.min(5, violations.size()))));
    }

    // ------------------------------------------------------------------ adı konmuş senaryolar

    /**
     * KIRMIZI (sıralı teslim, gerçek akış): NEW kartlı 3D/2D, cevap kayboldu → VERIFYING → backend REVIEW(NEW).
     * Bu arada müşteri eski sekmedeki iptal edilmiş formu (OLD) öder; iyzico-service settleLateForm ile
     * OLD'u SUCCEEDED yapar (NEW VERIFYING aktif ama SUCCEEDED aktif sayılmaz, tek-başarı boş).
     * Backend kaydı OLD'a geçirip PAID yapar. NEW'in parası da çekilmişse iyzico-service verify()'da
     * SUCCEEDED yazamaz (tek-başarı indeksi), VERIFYING'de kalır ve yeni olay yayınlamaz.
     * Beklenen: NEW için admin uyarısı. Gerçekleşen: uyarı yok, NEW'in parası hiçbir yerde görünmüyor.
     */
    @org.junit.jupiter.api.Test
    void reviewAttemptDisplacedByLateFormSuccessIsNotSilentlyDropped() {
        String problem = run(List.of(new Ev(OLD, "FAILED", 10), new Ev(NEW, "VERIFYING", 11), new Ev(OLD, "SUCCEEDED", 12)),
                false, "FS", "V");
        assertTrue(problem == null, problem);
    }

    /**
     * KIRMIZI (sırası karışık): NEW SUCCEEDED (11) yayınlanır, ardından OLD'un geç ödenen formu ikinci
     * çekim olduğu için VERIFYING (12) olur. OLD:V12 kuyrukta önce teslim edilir: PENDING kayıt OLD'a
     * geçer (REVIEW), sonra NEW:S11 kaydı NEW'e geri alır (PAID). OLD için uyarı açılmaz.
     */
    @org.junit.jupiter.api.Test
    void olderAttemptVerifyingDeliveredBeforeCurrentSuccessIsNotSilentlyDropped() {
        String problem = run(List.of(new Ev(OLD, "FAILED", 10), new Ev(OLD, "VERIFYING", 12), new Ev(NEW, "SUCCEEDED", 11)),
                false, "FV", "S");
        assertTrue(problem == null, problem);
    }

    // ------------------------------------------------------------------ tek senaryo

    private String run(List<Ev> delivered, boolean redeliver, String oldHistory, String newHistory) {
        Set<String> processedIds = new HashSet<>();
        ProcessedMessages processed = mock(ProcessedMessages.class);
        // redeliver=true: işlenmiş mesaj kaydı temizlenmiş (ProcessedMessagesCleanup) ya da admin ölü
        // mektubu yeniden gönderdi: aynı mesaj ikinci kez işlenir.
        when(processed.markProcessed(anyString(), anyString())).thenAnswer(inv ->
                redeliver || processedIds.add(inv.getArgument(0)));

        PaymentRepository payments = mock(PaymentRepository.class);
        UserRepository users = mock(UserRepository.class);
        User user = User.builder().id(7L).username("buyer").build();
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        PaymentService paymentService = new PaymentService(mock(OrderRepository.class), payments,
                mock(ProductRepository.class), users, mock(CartItemRepository.class),
                mock(IyzicoServiceClient.class), mock(OutboxRelay.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), null);

        List<PaymentAlert> alerts = new ArrayList<>();
        PaymentAlertRepository alertRepo = mock(PaymentAlertRepository.class);
        when(alertRepo.existsByAttemptId(any())).thenAnswer(inv ->
                alerts.stream().anyMatch(a -> a.getAttemptId().equals(inv.getArgument(0))));
        when(alertRepo.save(any(PaymentAlert.class))).thenAnswer(inv -> {
            alerts.add(inv.getArgument(0));
            return inv.getArgument(0);
        });

        Order order = new Order();
        order.setId(42L);
        order.setUser(user);
        Payment payment = new Payment();
        payment.setOrder(order);
        payment.setStatus(PaymentStatus.PENDING);
        payment.setAttemptId(NEW);
        when(payments.findByOrderIdForUpdate(42L)).thenReturn(Optional.of(payment));

        PaymentEventHandler handler = new PaymentEventHandler(processed, payments, paymentService,
                new ExtraPaymentAlerts(alertRepo), new PaymentResultWaiters(),
                Clock.fixed(Instant.parse("2026-11-12T10:00:30Z"), ZoneOffset.UTC));

        List<Ev> all = new ArrayList<>(delivered);
        if (redeliver) {
            all.addAll(delivered);
        }
        for (Ev ev : all) {
            handler.handle(ev.id(), event(ev));
        }

        String label = "OLD=" + oldHistory + " NEW=" + newHistory + " teslim=" + describe(delivered)
                + (redeliver ? " (+tekrar)" : "") + " → kayıt " + name(payment.getAttemptId()) + "/"
                + payment.getStatus() + ", uyarılar=" + alerts.stream().map(a -> name(a.getAttemptId())).toList();
        Map<UUID, String> finalState = Map.of(OLD, last(oldHistory), NEW, last(newHistory));
        for (UUID attempt : List.of(OLD, NEW)) {
            boolean mayBeCharged = !finalState.get(attempt).equals("FAILED");
            boolean counted = attempt.equals(payment.getAttemptId())
                    && (payment.getStatus() == PaymentStatus.PAID || payment.getStatus() == PaymentStatus.REVIEW);
            boolean alerted = alerts.stream().anyMatch(a -> a.getAttemptId().equals(attempt));
            if (mayBeCharged && !counted && !alerted) {
                return "I1 " + name(attempt) + " parası kayboldu: " + label;
            }
            if (attempt.equals(payment.getAttemptId()) && payment.getStatus() == PaymentStatus.PAID && alerted) {
                return "I2 " + name(attempt) + " hem siparişe sayıldı hem fazladan ödeme uyarısı: " + label;
            }
        }
        if (payment.getStatus() == PaymentStatus.PAID && !finalState.get(payment.getAttemptId()).equals("SUCCEEDED")) {
            return "I3 PAID ama denemenin sonu " + finalState.get(payment.getAttemptId()) + ": " + label;
        }
        return null;
    }

    // ------------------------------------------------------------------ yardımcılar

    private static String last(String history) {
        List<String> steps = HISTORIES.get(history);
        return steps.get(steps.size() - 1);
    }

    private static String name(UUID attempt) {
        return OLD.equals(attempt) ? "OLD" : NEW.equals(attempt) ? "NEW" : String.valueOf(attempt);
    }

    private static String describe(List<Ev> events) {
        return events.stream().map(e -> name(e.attempt()) + ":" + e.status().charAt(0) + e.sequence()).toList().toString();
    }

    /** İki denemenin yayın sıraları (her denemenin kendi sırası korunur); sıra numarası yayın sırasıdır. */
    private static List<List<Ev>> interleavings(String oldHistory, String newHistory) {
        List<List<Ev>> result = new ArrayList<>();
        interleave(HISTORIES.get(oldHistory), 0, HISTORIES.get(newHistory), 0, new ArrayList<>(), result);
        // NEW, OLD'un ilk FAILED'ından sonra açılır. OLD'un geç VERIFYING'i (FAILED'dan sonra) yalnız NEW
        // aktif değilken (SUCCEEDED/FAILED olduktan sonra) yazılabilir: VERIFYING "tek aktif deneme"ye girer.
        result.removeIf(order -> {
            int oldFailed = -1;
            int firstNew = Integer.MAX_VALUE;
            int newTerminal = Integer.MAX_VALUE;
            int oldLateVerifying = -1;
            for (int i = 0; i < order.size(); i++) {
                Ev ev = order.get(i);
                if (ev.attempt().equals(OLD) && ev.status().equals("FAILED") && oldFailed < 0) {
                    oldFailed = i;
                }
                if (ev.attempt().equals(OLD) && ev.status().equals("VERIFYING") && oldFailed >= 0) {
                    oldLateVerifying = i;
                }
                if (ev.attempt().equals(NEW) && firstNew == Integer.MAX_VALUE) {
                    firstNew = i;
                }
                if (ev.attempt().equals(NEW) && !ev.status().equals("VERIFYING") && newTerminal == Integer.MAX_VALUE) {
                    newTerminal = i;
                }
            }
            return oldFailed > firstNew || (oldLateVerifying >= 0 && oldLateVerifying < newTerminal);
        });
        return result;
    }

    private static void interleave(List<String> a, int i, List<String> b, int j, List<Ev> acc, List<List<Ev>> out) {
        if (i == a.size() && j == b.size()) {
            out.add(new ArrayList<>(acc));
            return;
        }
        long seq = 10 + acc.size();
        if (i < a.size()) {
            acc.add(new Ev(OLD, a.get(i), seq));
            interleave(a, i + 1, b, j, acc, out);
            acc.remove(acc.size() - 1);
        }
        if (j < b.size()) {
            acc.add(new Ev(NEW, b.get(j), seq));
            interleave(a, i, b, j + 1, acc, out);
            acc.remove(acc.size() - 1);
        }
    }

    private static List<List<Ev>> permutations(List<Ev> events) {
        Set<List<Ev>> out = new LinkedHashSet<>();
        permute(new ArrayList<>(events), 0, out);
        return new ArrayList<>(out);
    }

    private static void permute(List<Ev> list, int k, Set<List<Ev>> out) {
        if (k == list.size()) {
            out.add(new ArrayList<>(list));
            return;
        }
        for (int i = k; i < list.size(); i++) {
            java.util.Collections.swap(list, k, i);
            permute(list, k + 1, out);
            java.util.Collections.swap(list, k, i);
        }
    }

    private static PaymentEvent event(Ev ev) {
        String type = switch (ev.status()) {
            case "SUCCEEDED" -> "PaymentSucceeded";
            case "FAILED" -> "PaymentFailed";
            default -> "PaymentVerifying";
        };
        return new PaymentEvent(ev.id(), type, 1, "2026-11-12T10:00:00Z", "t".repeat(32),
                new PaymentEvent.Data(ev.attempt(), 42L, ev.status(), new BigDecimal("25.00"), "TRY", false,
                        "iyzico-" + ev.attempt().toString().substring(9, 13),
                        "FAILED".equals(ev.status()) ? "cancelled" : null),
                ev.sequence());
    }
}
