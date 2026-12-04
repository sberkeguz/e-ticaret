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
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * QA (3. tur): ödeme olay uzlaştırmasının özellik tabanlı testi. 2-3 deneme, her denemenin iyzico-service
 * tarafında gerçekleşebilen geçmişi {SUCCEEDED, VERIFYING, FAILED, EXTRA_CHARGED, REFUNDED} adımlarından,
 * tüm denemeler için ortak artan sıra numarası; rastgele yayın sırası (interleaving), rastgele teslim
 * sırası (permütasyon) ve rastgele tekrar teslim (aynı messageId: processed_messages ayıklar; yeni
 * messageId: kayıt temizlenmiş/ölü mektup yeniden gönderilmiş, aynı sıra ikinci kez gelir).
 *
 * Gerçekçilik kısıtları (iyzico-service): siparişte en çok bir deneme SUCCEEDED olur (tek başarı indeksi);
 * EXTRA_CHARGED yalnız FAILED form denemesinde yayınlanır; REFUNDED yalnız SUCCEEDED'dan sonra gelir.
 *
 * Değişmezler (son durum):
 *  I1 parası çekilmiş/çekilmiş olabilecek (sonu SUCCEEDED/VERIFYING ya da en az bir kez EXTRA_CHARGED)
 *     her deneme ya siparişe sayılır ya da açık bir admin uyarısı vardır;
 *  I2 sayılan denemenin açık uyarısı yoktur (aynı para iki kez sayılmaz);
 *  I3 PAID ise sayılan denemenin sonu SUCCEEDED'dır; kayıt PAID ise siparişte bir SUCCEEDED vardır;
 *  I4 son kayıt durumu ve sayılan deneme teslim sırasından ve tekrar teslimden bağımsızdır;
 *  I5 açık uyarı kümesi teslim sırasından bağımsızdır (aynı olaylar, aynı admin iş yükü).
 */
class PaymentReconciliationPropertyQaTest {
    private static final UUID A = UUID.fromString("0b6c1f7e-aaaa-4222-8333-944455566677");
    private static final UUID B = UUID.fromString("0b6c1f7e-bbbb-4222-8333-944455566677");
    private static final UUID C = UUID.fromString("0b6c1f7e-cccc-4222-8333-944455566677");

    /** iyzico-service'te gerçekleşebilen deneme geçmişleri (yayın sırasıyla). */
    private static final Map<String, List<String>> HISTORIES = new LinkedHashMap<>();

    static {
        HISTORIES.put("-", List.of());
        HISTORIES.put("S", List.of("SUCCEEDED"));
        HISTORIES.put("F", List.of("FAILED"));
        HISTORIES.put("V", List.of("VERIFYING"));
        HISTORIES.put("VV", List.of("VERIFYING", "VERIFYING"));          // noteSecondPayment yeniden yayını
        HISTORIES.put("VS", List.of("VERIFYING", "SUCCEEDED"));
        HISTORIES.put("VF", List.of("VERIFYING", "FAILED"));
        HISTORIES.put("FS", List.of("FAILED", "SUCCEEDED"));             // iptal edilmiş form geç ödendi
        HISTORIES.put("FV", List.of("FAILED", "VERIFYING"));
        HISTORIES.put("FX", List.of("FAILED", "EXTRA_CHARGED"));         // sayılamayan çekim
        HISTORIES.put("FXS", List.of("FAILED", "EXTRA_CHARGED", "SUCCEEDED"));   // engel kalktı
        HISTORIES.put("FXV", List.of("FAILED", "EXTRA_CHARGED", "VERIFYING"));
        HISTORIES.put("FXVF", List.of("FAILED", "EXTRA_CHARGED", "VERIFYING", "FAILED"));
        HISTORIES.put("SR", List.of("SUCCEEDED", "REFUNDED"));
    }

    record Ev(UUID attempt, String status, long sequence) {
        String id() {
            return attempt.toString().substring(9, 13) + "-" + sequence;
        }
    }

    record Delivery(Ev ev, String messageId) {
    }

    record Outcome(PaymentStatus status, UUID counted, Set<String> openAlerts, String problem) {
    }

    // ------------------------------------------------------------------ sahte ortam (tek kurulum)

    private final Set<String> processedIds = new HashSet<>();
    private final List<PaymentAlert> alerts = new ArrayList<>();
    private Payment payment;
    private final PaymentEventHandler handler;

    PaymentReconciliationPropertyQaTest() {
        ProcessedMessages processed = mock(ProcessedMessages.class);
        when(processed.markProcessed(anyString(), anyString())).thenAnswer(inv -> processedIds.add(inv.getArgument(0)));
        PaymentRepository payments = mock(PaymentRepository.class);
        when(payments.findByOrderIdForUpdate(42L)).thenAnswer(inv -> Optional.of(payment));
        UserRepository users = mock(UserRepository.class);
        User user = User.builder().id(7L).username("buyer").build();
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        PaymentService paymentService = new PaymentService(mock(OrderRepository.class), payments,
                mock(ProductRepository.class), users, mock(CartItemRepository.class),
                mock(IyzicoServiceClient.class), mock(OutboxRelay.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), null);
        PaymentAlertRepository alertRepo = mock(PaymentAlertRepository.class);
        when(alertRepo.existsByAttemptId(any())).thenAnswer(inv ->
                alerts.stream().anyMatch(a -> a.getAttemptId().equals(inv.getArgument(0))));
        when(alertRepo.findByAttemptId(any())).thenAnswer(inv ->
                alerts.stream().filter(a -> a.getAttemptId().equals(inv.getArgument(0))).findFirst());
        when(alertRepo.save(any(PaymentAlert.class))).thenAnswer(inv -> {
            alerts.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        handler = new PaymentEventHandler(processed, payments, paymentService,
                new ExtraPaymentAlerts(alertRepo), new PaymentResultWaiters(),
                Clock.fixed(Instant.parse("2026-11-12T10:00:30Z"), ZoneOffset.UTC));
        payment = freshPayment(user);
    }

    private Payment freshPayment(User user) {
        Order order = new Order();
        order.setId(42L);
        order.setUser(user);
        order.setTotal(new BigDecimal("25.00"));
        Payment fresh = new Payment();
        fresh.setOrder(order);
        fresh.setStatus(PaymentStatus.PENDING);
        fresh.startAttempt(C);   // backend'in en son başlattığı deneme C; A, B eski form denemeleri
        return fresh;
    }

    // ------------------------------------------------------------------ özellik testi

    /** I1, I2, I3, I6: para kaybolmaz, iki kez sayılmaz, PAID doğru denemede, işleyici patlamaz. */
    @Test
    void randomDeliveryOrdersNeverLoseOrDoubleCountMoney() {
        assertNoViolations(randomViolations(), "I1", "I2", "I3", "I6");
    }

    /** I4: kayıt durumu ve sayılan deneme teslim sırasından bağımsız. */
    @Test
    void randomDeliveryOrdersReachTheSameRecordState() {
        assertNoViolations(randomViolations(), "I4");
    }

    /** I5: açık uyarı kümesi teslim sırasından bağımsız. */
    @Test
    void randomDeliveryOrdersLeaveTheSameOpenAlerts() {
        assertNoViolations(randomViolations(), "I5");
    }

    /**
     * KIRMIZI (adı konmuş, I1). C (backend'in başlattığı form): F10 → EXTRA_CHARGED12 (para çekildi, sayılamaz)
     * → VERIFYING13 (engel kalktı) → FAILED14. EXTRA_CHARGED12 tekrar deneme kuyruğuna düştüğü için V13'ten
     * sonra teslim edilir. Beklenen: "para çekildi" bilgisi kalıcı (extra_charged), C için açık uyarı.
     * Gerçekleşen: X12 "eski olay" diye atlanır (deneme FAILED değil VERIFYING), extra_charged yazılmaz;
     * F14 denemeyi FAILED yapar, kayıt PENDING, uyarı yok: çekilen para hiçbir yerde görünmüyor.
     */
    @Test
    void lateExtraChargeDeliveredWhileAttemptIsVerifyingIsNotForgotten() {
        Map<UUID, String> histories = new LinkedHashMap<>();
        histories.put(C, "FXVF");
        Ev f10 = new Ev(C, "FAILED", 10);
        Ev x12 = new Ev(C, "EXTRA_CHARGED", 12);
        Ev v13 = new Ev(C, "VERIFYING", 13);
        Ev f14 = new Ev(C, "FAILED", 14);
        Outcome outcome = run(inOrder(List.of(f10, v13, x12, f14)), histories);
        assertTrue(outcome.problem() == null, String.valueOf(outcome.problem()));
    }

    private Map<String, String> randomViolations() {
        Random random = new Random(20261127L);
        List<String> names = new ArrayList<>(HISTORIES.keySet());
        Map<String, String> violations = new LinkedHashMap<>();
        int scenarios = 0;
        while (scenarios < 2500) {
            int attemptCount = 2 + random.nextInt(2);
            List<UUID> attempts = attemptCount == 2 ? List.of(B, C) : List.of(A, B, C);
            Map<UUID, String> histories = new LinkedHashMap<>();
            for (UUID attempt : attempts) {
                histories.put(attempt, names.get(random.nextInt(names.size())));
            }
            long successes = histories.values().stream().filter(h -> h.contains("S")).count();
            if (successes > 1 || histories.values().stream().allMatch("-"::equals)) {
                continue;   // tek başarı indeksi: iki deneme SUCCEEDED olamaz
            }
            scenarios++;
            List<Ev> emitted = interleave(histories, random);
            Outcome reference = run(inOrder(emitted), histories);
            String key = describeHistories(histories);
            if (reference.problem() != null) {
                violations.putIfAbsent(reference.problem().substring(0, 2) + " " + key,
                        reference.problem() + " | sıralı teslim " + describe(emitted));
            }
            for (int shuffle = 0; shuffle < 4; shuffle++) {
                List<Delivery> delivered = shuffledWithRedeliveries(emitted, random);
                Outcome outcome = run(delivered, histories);
                String label = " | " + key + " teslim=" + describeDeliveries(delivered);
                if (outcome.problem() != null) {
                    violations.putIfAbsent(outcome.problem().substring(0, 2) + " " + key, outcome.problem() + label);
                }
                if (reference.problem() == null && outcome.problem() == null
                        && (outcome.status() != reference.status() || !outcome.counted().equals(reference.counted()))) {
                    violations.putIfAbsent("I4 " + key, "I4 son durum teslim sırasına bağlı: sıralı "
                            + reference.status() + "/" + name(reference.counted()) + ", karışık "
                            + outcome.status() + "/" + name(outcome.counted()) + label);
                }
                if (reference.problem() == null && outcome.problem() == null
                        && !outcome.openAlerts().equals(reference.openAlerts())) {
                    violations.putIfAbsent("I5 " + key, "I5 açık uyarılar teslim sırasına bağlı: sıralı "
                            + reference.openAlerts() + ", karışık " + outcome.openAlerts() + label);
                }
            }
        }
        return violations;
    }

    private static void assertNoViolations(Map<String, String> violations, String... kinds) {
        List<String> listed = new ArrayList<>();
        for (String value : violations.values()) {
            for (String kind : kinds) {
                if (value.startsWith(kind + " ")) {
                    listed.add(value);
                }
            }
        }
        assertTrue(listed.isEmpty(), listed.size() + " farklı ihlal (" + String.join(",", kinds) + "); ilk 6:\n  "
                + String.join("\n  ", listed.subList(0, Math.min(6, listed.size()))));
    }

    /** Aynı olayın her biçimde tekrar teslimi (aynı messageId / yeni messageId) sonucu değiştirmez. */
    @Test
    void everySingleEventRedeliveredTwiceChangesNothing() {
        Map<String, String> violations = new LinkedHashMap<>();
        List<String> names = new ArrayList<>(HISTORIES.keySet());
        for (String b : names) {
            for (String c : names) {
                if ((b.contains("S") && c.contains("S")) || (b.equals("-") && c.equals("-"))) {
                    continue;
                }
                Map<UUID, String> histories = new LinkedHashMap<>();
                histories.put(B, b);
                histories.put(C, c);
                List<Ev> emitted = new ArrayList<>();
                long seq = 10;
                for (UUID attempt : histories.keySet()) {
                    for (String status : HISTORIES.get(histories.get(attempt))) {
                        emitted.add(new Ev(attempt, status, seq++));
                    }
                }
                Outcome reference = run(inOrder(emitted), histories);
                List<Delivery> doubled = new ArrayList<>();
                for (Ev ev : emitted) {
                    doubled.add(new Delivery(ev, ev.id()));
                    doubled.add(new Delivery(ev, ev.id()));
                    doubled.add(new Delivery(ev, ev.id() + "-yeniden"));
                }
                Outcome outcome = run(doubled, histories);
                if (reference.problem() != null || outcome.problem() != null) {
                    violations.putIfAbsent(b + c, String.valueOf(reference.problem() != null ? reference.problem() : outcome.problem()));
                } else if (outcome.status() != reference.status() || !outcome.counted().equals(reference.counted())
                        || !outcome.openAlerts().equals(reference.openAlerts())) {
                    violations.putIfAbsent(b + c, "B=" + b + " C=" + c + " tekrar teslim sonucu değiştirdi: "
                            + reference + " → " + outcome);
                }
            }
        }
        List<String> listed = new ArrayList<>(violations.values());
        assertTrue(listed.isEmpty(), listed.size() + " ihlal; ilk 8:\n  "
                + String.join("\n  ", listed.subList(0, Math.min(8, listed.size()))));
    }

    // ------------------------------------------------------------------ çalıştırma ve kontrol

    private Outcome run(List<Delivery> deliveries, Map<UUID, String> histories) {
        processedIds.clear();
        alerts.clear();
        payment = freshPayment(payment.getOrder().getUser());
        for (Delivery delivery : deliveries) {
            try {
                handler.handle(delivery.messageId(), event(delivery.ev()));
            } catch (RuntimeException e) {
                return new Outcome(payment.getStatus(), payment.getAttemptId(), Set.of(),
                        "I6 " + delivery.ev().id() + " işlenirken " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        Set<String> open = new TreeSet<>();
        for (PaymentAlert alert : alerts) {
            if (alert.getResolvedAt() == null) {
                open.add(name(alert.getAttemptId()));
            }
        }
        UUID counted = payment.getStatus() == PaymentStatus.PAID || payment.getStatus() == PaymentStatus.REVIEW
                ? payment.getAttemptId() : null;
        String state = "kayıt " + name(payment.getAttemptId()) + "/" + payment.getStatus() + " açık uyarılar=" + open;
        for (Map.Entry<UUID, String> entry : histories.entrySet()) {
            List<String> steps = HISTORIES.get(entry.getValue());
            if (steps.isEmpty()) {
                continue;
            }
            String last = lastMoneyRelevant(steps);
            boolean money = last.equals("SUCCEEDED") || last.equals("VERIFYING") || steps.contains("EXTRA_CHARGED");
            boolean isCounted = entry.getKey().equals(counted);
            boolean alerted = open.contains(name(entry.getKey()));
            if (money && !isCounted && !alerted) {
                return new Outcome(payment.getStatus(), counted, open, "I1 " + name(entry.getKey())
                        + " (" + entry.getValue() + ") parası sessizce kayboldu: " + state);
            }
            if (isCounted && alerted) {
                return new Outcome(payment.getStatus(), counted, open, "I2 " + name(entry.getKey())
                        + " hem sayıldı hem açık uyarı: " + state);
            }
        }
        if (payment.getStatus() == PaymentStatus.PAID
                && !lastMoneyRelevant(HISTORIES.get(histories.get(payment.getAttemptId()))).equals("SUCCEEDED")) {
            return new Outcome(payment.getStatus(), counted, open, "I3 PAID ama sayılan denemenin sonu SUCCEEDED değil: " + state);
        }
        return new Outcome(payment.getStatus(), counted == null ? new UUID(0, 0) : counted, open, null);
    }

    /** REFUNDED backend kaydını değiştirmeyen bilgi olayıdır; para durumu ondan önceki son adımdır. */
    private static String lastMoneyRelevant(List<String> steps) {
        for (int i = steps.size() - 1; i >= 0; i--) {
            if (!steps.get(i).equals("REFUNDED")) {
                return steps.get(i);
            }
        }
        return "FAILED";
    }

    // ------------------------------------------------------------------ üreteçler

    private static List<Ev> interleave(Map<UUID, String> histories, Random random) {
        Map<UUID, Integer> next = new LinkedHashMap<>();
        histories.keySet().forEach(a -> next.put(a, 0));
        List<Ev> out = new ArrayList<>();
        long seq = 10;
        while (true) {
            List<UUID> ready = new ArrayList<>();
            for (UUID attempt : histories.keySet()) {
                if (next.get(attempt) < HISTORIES.get(histories.get(attempt)).size()) {
                    ready.add(attempt);
                }
            }
            if (ready.isEmpty()) {
                return out;
            }
            UUID pick = ready.get(random.nextInt(ready.size()));
            int index = next.get(pick);
            out.add(new Ev(pick, HISTORIES.get(histories.get(pick)).get(index), seq++));
            next.put(pick, index + 1);
        }
    }

    private static List<Delivery> inOrder(List<Ev> emitted) {
        return emitted.stream().map(ev -> new Delivery(ev, ev.id())).toList();
    }

    private static List<Delivery> shuffledWithRedeliveries(List<Ev> emitted, Random random) {
        List<Delivery> out = new ArrayList<>(inOrder(emitted));
        for (Ev ev : emitted) {
            int roll = random.nextInt(4);
            if (roll == 0) {
                out.add(new Delivery(ev, ev.id()));                 // aynı messageId: ayıklanır
            } else if (roll == 1) {
                out.add(new Delivery(ev, ev.id() + "-yeniden"));    // kayıt temizlenmiş: yine işlenir
            }
        }
        Collections.shuffle(out, random);
        return out;
    }

    private static PaymentEvent event(Ev ev) {
        String type = switch (ev.status()) {
            case "SUCCEEDED" -> "PaymentSucceeded";
            case "FAILED" -> "PaymentFailed";
            case "EXTRA_CHARGED" -> "PaymentExtraCharged";
            case "REFUNDED" -> "PaymentRefunded";
            default -> "PaymentVerifying";
        };
        return new PaymentEvent(ev.id(), type, 1, "2026-11-12T10:00:00Z", "t".repeat(32),
                new PaymentEvent.Data(ev.attempt(), 42L, ev.status(), new BigDecimal("25.00"), "TRY", false,
                        "iyzico-" + ev.attempt().toString().substring(9, 13),
                        "FAILED".equals(ev.status()) ? "cancelled" : null),
                ev.sequence());
    }

    private static String name(UUID attempt) {
        if (A.equals(attempt)) return "A";
        if (B.equals(attempt)) return "B";
        if (C.equals(attempt)) return "C";
        return attempt == null || attempt.equals(new UUID(0, 0)) ? "-" : attempt.toString();
    }

    private static String describeHistories(Map<UUID, String> histories) {
        StringBuilder out = new StringBuilder();
        histories.forEach((attempt, history) -> out.append(name(attempt)).append('=').append(history).append(' '));
        return out.toString().trim();
    }

    private static String describe(List<Ev> events) {
        return events.stream().map(e -> name(e.attempt()) + ":" + e.status().charAt(0) + e.sequence()).toList().toString();
    }

    private static String describeDeliveries(List<Delivery> deliveries) {
        return deliveries.stream().map(d -> name(d.ev().attempt()) + ":" + d.ev().status().charAt(0) + d.ev().sequence()
                + (d.messageId().endsWith("-yeniden") ? "*" : "")).toList().toString();
    }
}
