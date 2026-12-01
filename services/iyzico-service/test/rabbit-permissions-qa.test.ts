import { type INestApplication } from "@nestjs/common";
import { type ChannelModel, connect } from "amqplib";
import { randomUUID } from "node:crypto";
import { afterAll, beforeAll, describe, expect, inject, it } from "vitest";
import { OutboxRelay } from "../src/events/outbox-relay.js";
import { PAYMENTS_EXCHANGE, type PaymentEvent } from "../src/events/payment-events.js";
import { PaymentAttemptService } from "../src/payment/payment-attempt.service.js";
import { PrismaService } from "../src/prisma.service.js";
import { createTestApp, newKey, newOrderId, paymentRequest } from "./test-app.js";

const TRACE = "f".repeat(32);
const EVENTS_QUEUE = "test.qa.payment-events";

/**
 * QA: dar izinli iyzico kullanıcısında tek bir izinsiz outbox satırı (403) sonrasındaki gerçek olayları
 * da durdurmamalı. Satırlar sırayla ve tek onayla gönderildiği için 403 kanalı kapatır, tüm parti geri alınır;
 * en eski satır her turda yine ilk sırada olduğundan iyzico'nun BÜTÜN ödeme olayları durur (backend ödemeyi
 * hiç öğrenmez). Bugün yalnız payment.[a-z_]+ anahtarları izinli: yeni bir anahtar (ör. "payment.extra-charged",
 * "payment.v2.succeeded") ya da eski sürümden kalmış bir satır bu duruma sokar.
 */
describe("QA: 403 alan outbox satırı diğer olayları durdurmamalı", () => {
  let app: INestApplication;
  let payments: PaymentAttemptService;
  let db: PrismaService;
  let relay: OutboxRelay;
  let admin: ChannelModel;

  beforeAll(async () => {
    ({ app } = await createTestApp({ rabbitmqUrl: inject("iyzicoRabbitmqUrl"), outboxIntervalMs: 3_600_000 }));
    payments = app.get(PaymentAttemptService);
    db = app.get(PrismaService);
    relay = app.get(OutboxRelay);
    await relay.publishPending();
    admin = await connect(inject("rabbitmqUrl"));
    const channel = await admin.createChannel();
    await channel.assertQueue(EVENTS_QUEUE, { durable: true });
    await channel.bindQueue(EVENTS_QUEUE, PAYMENTS_EXCHANGE, "payment.#");
    await channel.purgeQueue(EVENTS_QUEUE);
    await channel.close();
  });
  afterAll(async () => {
    await admin?.close();
    await app?.close();
  });

  it("izinsiz anahtarlı eski satır varken yeni payment.succeeded yine yayınlanır", async () => {
    const poisonId = randomUUID();
    await db.outboxMessage.create({
      data: {
        id: poisonId,
        exchange: PAYMENTS_EXCHANGE,
        routingKey: "payment.extra-charged", // tire: ^payment\.[a-z_]+$ dışında
        type: "PaymentExtraCharged",
        payload: { version: 1, traceId: TRACE, data: { attemptId: randomUUID() } },
        createdAt: new Date(Date.now() - 60_000),
      },
    });
    try {
      const paid = (await payments.start(newKey(), TRACE, paymentRequest(newOrderId(), 41))).view;
      for (let i = 0; i < 3; i++) {
        await relay.publishPending();
      }
      const rows = (await db.outboxMessage.findMany()).filter(
        (row) => (row.payload as unknown as PaymentEvent).data?.attemptId === paid.attemptId,
      );
      expect(rows.length).toBeGreaterThan(0);
      expect(
        rows.map((row) => ({ routingKey: row.routingKey, publishedAt: row.publishedAt, lastError: row.lastError })),
        "gerçek ödeme olayı, önündeki izinsiz satır yüzünden yayınlanmadı",
      ).toEqual(rows.map((row) => expect.objectContaining({ routingKey: row.routingKey, publishedAt: expect.any(Date) })));
      // İzinsiz satır silinmez, atlanmaz: next_attempt_at ile kenara alınır, sebebi yazılır.
      const poison = await db.outboxMessage.findUniqueOrThrow({ where: { id: poisonId } });
      expect(poison).toMatchObject({ publishedAt: null, nextAttemptAt: expect.any(Date) });
      expect(poison.lastError).toContain("ACCESS_REFUSED");
    } finally {
      await db.outboxMessage.delete({ where: { id: poisonId } });
      await relay.publishPending();
    }
  });
});
