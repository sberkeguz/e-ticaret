package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.payment.alerts.PaymentAlert.Kind;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation.Attempt;
import com.sarikaya.e_ticaret.payment.service.PaymentAttemptReconciliation.Decision;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Saf uzlaştırma kararı: siparişin deneme sonuçları kümesi → ödeme kaydının durumu, baktığı deneme
 * ve açık olması gereken uyarılar. Karar olayların geliş sırasına bağlı değildir.
 */
class PaymentAttemptReconciliationTest {
    private static final UUID A = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    private static final UUID B = UUID.fromString("00000000-0000-4000-8000-00000000000b");
    private static final UUID C = UUID.fromString("00000000-0000-4000-8000-00000000000c");

    private static Attempt at(UUID id, String status, long seq) {
        return new Attempt(id, status, seq);
    }

    private static Decision decide(PaymentStatus status, UUID current, UUID started, Attempt... attempts) {
        return PaymentAttemptReconciliation.decide(status, current, started, List.of(attempts));
    }

    @Test
    void onlyFailedAttemptsLeaveOrderPendingOnTheStartedAttempt() {
        Decision d = decide(PaymentStatus.REVIEW, A, B, at(A, "FAILED", 3), at(B, "FAILED", 4));
        assertEquals(new Decision(PaymentStatus.PENDING, B, Map.of()), d);
    }

    @Test
    void noKnownAttemptKeepsPendingRecord() {
        assertEquals(new Decision(PaymentStatus.PENDING, A, Map.of()), decide(PaymentStatus.PENDING, A, A));
    }

    @Test
    void successPaysPendingOrder() {
        assertEquals(new Decision(PaymentStatus.PAID, A, Map.of()),
                decide(PaymentStatus.PENDING, B, B, at(A, "SUCCEEDED", 5), at(B, "FAILED", 6)));
    }

    @Test
    void alreadyCountedSuccessStaysEvenIfAnotherSuccessHasLowerSequence() {
        assertEquals(new Decision(PaymentStatus.PAID, A, Map.of(B, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.PAID, A, A, at(A, "SUCCEEDED", 9), at(B, "SUCCEEDED", 2)));
    }

    @Test
    void successBeatsReviewAndReviewAttemptGetsAlert() {
        assertEquals(new Decision(PaymentStatus.PAID, B, Map.of(A, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.REVIEW, A, A, at(A, "VERIFYING", 3), at(B, "SUCCEEDED", 4)));
    }

    @Test
    void twoUncountedSuccessesPickTheFirstSuccess() {
        assertEquals(new Decision(PaymentStatus.PAID, B, Map.of(A, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.PENDING, C, C, at(A, "SUCCEEDED", 8), at(B, "SUCCEEDED", 7)));
    }

    @Test
    void twoVerifyingPreferTheAttemptTheBackendStarted() {
        Decision expected = new Decision(PaymentStatus.REVIEW, B, Map.of(A, Kind.SECOND_PAYMENT));
        assertEquals(expected, decide(PaymentStatus.REVIEW, A, B, at(A, "VERIFYING", 3), at(B, "VERIFYING", 9)));
        assertEquals(expected, decide(PaymentStatus.REVIEW, A, B, at(A, "VERIFYING", 13), at(B, "VERIFYING", 9)));
    }

    @Test
    void twoVerifyingWithoutStartedAmongThemPickLowestSequence() {
        assertEquals(new Decision(PaymentStatus.REVIEW, B, Map.of(A, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.PENDING, C, C, at(A, "VERIFYING", 8), at(B, "VERIFYING", 7), at(C, "FAILED", 9)));
    }

    @Test
    void extraChargedIsNeverCountedAndAlwaysAlerted() {
        assertEquals(new Decision(PaymentStatus.PENDING, A, Map.of(B, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.PENDING, A, A, at(B, "EXTRA_CHARGED", 4)));
        assertEquals(new Decision(PaymentStatus.PAID, A, Map.of(B, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.PAID, A, A, at(A, "SUCCEEDED", 3), at(B, "EXTRA_CHARGED", 2)));
    }

    @Test
    void extraChargedOnTheCountedAttemptMovesTheCountAway() {
        assertEquals(new Decision(PaymentStatus.PAID, B, Map.of(A, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.PAID, A, A, at(A, "EXTRA_CHARGED", 3), at(B, "SUCCEEDED", 4)));
    }

    @Test
    void paidOrderIsNeverDowngradedWhenNoOtherSuccessExists() {
        // Sayılan denemeye sonradan "sayılamaz" denirse sipariş (belki kargoda) geri açılmaz; para izi kayıtta.
        assertEquals(new Decision(PaymentStatus.PAID, A, Map.of(B, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.PAID, A, A, at(A, "EXTRA_CHARGED", 3), at(B, "VERIFYING", 4)));
    }

    @Test
    void expiredOrCancelledOrderIsNeverReopenedEveryChargeIsLate() {
        for (PaymentStatus closed : List.of(PaymentStatus.EXPIRED, PaymentStatus.CANCELLED, PaymentStatus.FAILED)) {
            assertEquals(new Decision(closed, A, Map.of(A, Kind.LATE_PAYMENT, B, Kind.LATE_PAYMENT, C, Kind.LATE_PAYMENT)),
                    decide(closed, A, A, at(A, "SUCCEEDED", 3), at(B, "VERIFYING", 4), at(C, "EXTRA_CHARGED", 5)));
        }
    }

    @Test
    void refundedOrderKeepsItsAttemptOthersAreSecondPayments() {
        assertEquals(new Decision(PaymentStatus.REFUNDED, A, Map.of(B, Kind.SECOND_PAYMENT)),
                decide(PaymentStatus.REFUNDED, A, A, at(A, "SUCCEEDED", 3), at(B, "SUCCEEDED", 4)));
    }

    @Test
    void decisionDoesNotDependOnInputOrder() {
        List<Attempt> attempts = new ArrayList<>(List.of(at(A, "VERIFYING", 5), at(B, "VERIFYING", 6),
                at(C, "SUCCEEDED", 7), at(UUID.randomUUID(), "FAILED", 1)));
        Decision first = PaymentAttemptReconciliation.decide(PaymentStatus.PENDING, A, null, attempts);
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(attempts);
            assertEquals(first, PaymentAttemptReconciliation.decide(PaymentStatus.PENDING, A, null, attempts));
        }
        assertEquals(new Decision(PaymentStatus.PAID, C, Map.of(A, Kind.SECOND_PAYMENT, B, Kind.SECOND_PAYMENT)), first);
    }

    // mayHaveCharged: deneme bir kez bile "para çekilmiş olabilir" (VERIFYING/EXTRA_CHARGED) bildirildiyse,
    // sonu FAILED olsa da sayılmadıkça uyarıdır (FAILED, iyzico-service'te kesin kanıt değil: NOT_FOUND çıkarımı).

    @Test
    void failedAttemptThatOnceReportedVerifyingIsStillAlertedWhenNotCounted() {
        Decision d = PaymentAttemptReconciliation.decide(PaymentStatus.REVIEW, A, A,
                List.of(new Attempt(A, "FAILED", 4L, true)));
        assertEquals(new Decision(PaymentStatus.PENDING, A, Map.of(A, Kind.SECOND_PAYMENT)), d);
    }

    @Test
    void flaggedFailedAttemptIsNeverCounted() {
        Decision d = PaymentAttemptReconciliation.decide(PaymentStatus.PENDING, B, B,
                List.of(new Attempt(A, "FAILED", 4L, true), at(B, "SUCCEEDED", 5)));
        assertEquals(new Decision(PaymentStatus.PAID, B, Map.of(A, Kind.SECOND_PAYMENT)), d);
    }

    // keep: kargoya verilmiş siparişte kayıt olduğu gibi kalır; sayılmayan her para çekilmiş deneme uyarıdır.

    @Test
    void keptPendingRecordCountsNothingEverySuccessIsAlerted() {
        assertEquals(new Decision(PaymentStatus.PENDING, A, Map.of(A, Kind.SECOND_PAYMENT, B, Kind.SECOND_PAYMENT)),
                PaymentAttemptReconciliation.keep(PaymentStatus.PENDING, A,
                        List.of(at(A, "SUCCEEDED", 3), at(B, "VERIFYING", 4), at(C, "FAILED", 5))));
    }

    @Test
    void keptReviewRecordStillCountsItsOwnAttempt() {
        assertEquals(new Decision(PaymentStatus.REVIEW, A, Map.of(B, Kind.SECOND_PAYMENT)),
                PaymentAttemptReconciliation.keep(PaymentStatus.REVIEW, A,
                        List.of(at(A, "FAILED", 3), at(B, "EXTRA_CHARGED", 4))));
    }

    @Test
    void keptClosedRecordReportsLatePayments() {
        assertEquals(new Decision(PaymentStatus.CANCELLED, A, Map.of(A, Kind.LATE_PAYMENT)),
                PaymentAttemptReconciliation.keep(PaymentStatus.CANCELLED, A, List.of(at(A, "SUCCEEDED", 3))));
    }
}
