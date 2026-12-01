import { randomUUID } from "node:crypto";
import type { PaymentAttempt, Prisma } from "../generated/prisma/client.js";
import type { AttemptStatus } from "../attempt/attempt-status.js";

/**
 * Bu servisin yayınladığı olaylar. Kart verisi İÇERMEZ.
 *
 * Sürüm kuralı: alanlar silinmez ve anlamı değişmez, yalnızca yeni alan eklenir.
 * Dinleyiciler tanımadıkları alanı görmezden gelir. Kırıcı bir değişiklik gerekirse
 * yeni bir olay tipi (ör. PaymentSucceededV2) açılır.
 */
export const PAYMENTS_EXCHANGE = "payments";
/** Hiçbir kuyruğa yönlenemeyen mesaj kaybolmasın diye buraya düşer. */
export const UNROUTED_EXCHANGE = "payments.unrouted";
export const UNROUTED_QUEUE = "payments.unrouted";
export const EVENT_VERSION = 1;

/** Hangi durum hangi olayı doğurur. Ara durumlar (CREATED, SENT…) olay üretmez. */
const EVENTS: Partial<Record<AttemptStatus, { type: string; routingKey: string }>> = {
  SUCCEEDED: { type: "PaymentSucceeded", routingKey: "payment.succeeded" },
  FAILED: { type: "PaymentFailed", routingKey: "payment.failed" },
  VERIFYING: { type: "PaymentVerifying", routingKey: "payment.verifying" },
  REFUNDED: { type: "PaymentRefunded", routingKey: "payment.refunded" },
};

/**
 * Durumdan bağımsız olay: bu denemeden para çekildi (ya da ödeme numaralı belirsiz cevapla çekilmiş
 * olabilir) ama siparişin başka aktif/başarılı ödemesi olduğu için deneme SUCCEEDED/VERIFYING
 * yapılamadı; deneme FAILED kalır. "Ödenmedi" ANLAMINA GELMEZ: para siparişe sayılmaz, admin incelemeli.
 * Zarf diğer olaylarla aynıdır; data.status "EXTRA_CHARGED" taşınır (denemenin veritabanındaki durumu değil).
 */
export const EXTRA_CHARGED_EVENT = { type: "PaymentExtraCharged", routingKey: "payment.extra_charged" } as const;
export const EXTRA_CHARGED_STATUS = "EXTRA_CHARGED";

export interface PaymentEvent {
  messageId: string;
  type: string;
  version: number;
  /**
   * Olayın sırası (sürekli artar). Aynı ödemenin olayları kuyrukta yer değiştirse bile dinleyici,
   * elindekinden daha eski numaralı olayı uygulamaz. (Sürüm 1'e sonradan eklendi; eski olaylarda yok.)
   */
  sequence: number;
  occurredAt: string;
  traceId: string;
  data: {
    attemptId: string;
    orderId: number;
    /** Denemenin durumu; PaymentExtraCharged'da "EXTRA_CHARGED" (bkz. EXTRA_CHARGED_EVENT). */
    status: AttemptStatus | typeof EXTRA_CHARGED_STATUS;
    /** "12.50" gibi; para float ile taşınmaz */
    amount: string;
    currency: string;
    threeDS: boolean;
    iyzicoPaymentId: string | null;
    failureReason: string | null;
  };
}

/** Deneme bu duruma geçtiyse yazılacak outbox satırı; olay yoksa null. */
export function outboxRowFor(attempt: PaymentAttempt, sequence: number): Prisma.OutboxMessageCreateInput | null {
  const event = EVENTS[attempt.status];
  if (!event) {
    return null;
  }
  return buildRow(attempt, sequence, event, attempt.status);
}

/** PaymentExtraCharged outbox satırı: denemenin alanları, durum yerine "EXTRA_CHARGED". */
export function extraChargedOutboxRow(attempt: PaymentAttempt, sequence: number): Prisma.OutboxMessageCreateInput {
  return buildRow(attempt, sequence, EXTRA_CHARGED_EVENT, EXTRA_CHARGED_STATUS);
}

function buildRow(attempt: PaymentAttempt, sequence: number, event: { type: string; routingKey: string },
                  status: PaymentEvent["data"]["status"]): Prisma.OutboxMessageCreateInput {
  const messageId = randomUUID();
  const now = new Date();
  const payload: PaymentEvent = {
    messageId,
    type: event.type,
    version: EVENT_VERSION,
    sequence,
    occurredAt: now.toISOString(),
    traceId: attempt.traceId,
    data: {
      attemptId: attempt.id,
      orderId: Number(attempt.orderId),
      status,
      amount: attempt.amount.toFixed(2),
      currency: attempt.currency,
      threeDS: attempt.threeDS,
      iyzicoPaymentId: attempt.iyzicoPaymentId,
      failureReason: attempt.failureReason,
    },
  };
  return {
    id: messageId,
    // Relay aynı denemenin olaylarını bu kolona göre sırayla gönderir (bkz. OutboxRelay.publishBatch).
    attemptId: attempt.id,
    exchange: PAYMENTS_EXCHANGE,
    routingKey: event.routingKey,
    type: event.type,
    payload: payload as unknown as Prisma.InputJsonValue,
    createdAt: now,
  };
}
