import type { INestApplication } from "@nestjs/common";
import { type ChannelModel, connect, type GetMessage } from "amqplib";
import { randomUUID } from "node:crypto";
import pg from "pg";
import { afterAll, beforeAll, beforeEach, describe, expect, inject, it } from "vitest";
import { OutboxRelay } from "../src/events/outbox-relay.js";
import { PAYMENTS_EXCHANGE } from "../src/events/payment-events.js";
import { PrismaService } from "../src/prisma.service.js";
import { iyzicoTopicPermission, setIyzicoTopicPermission } from "./rabbit-api.js";
import { createTestApp } from "./test-app.js";

const TRACE = "c".repeat(32);
const QUEUE = "test.isolation.payment-events";
/** iyzico'nun konu izni ^payment\.[a-z_]+$: tire içeren anahtar 403 ACCESS_REFUSED alır. */
const REFUSED_KEY = "payment.extra-charged";

/**
 * Outbox'ta 403 alan (izinsiz) bir satır yalnız kendi denemesini bekletir:
 *  - aynı denemenin sonraki olayları onu geçmez (backend eski sıralı olayı atlar; geç kalan olay kaybolurdu),
 *  - başka denemelerin olayları yayınlanır,
 *  - satır silinmez, atlanmaz; gerçek sebep last_error'a yazılır, next_attempt_at ile artan aralıkla tekrar denenir.
 */
describe("outbox: 403 alan satır yalnız kendi denemesini bekletir", () => {
  let app: INestApplication;
  let db: PrismaService;
  let relay: OutboxRelay;
  let admin: ChannelModel;
  const ids: string[] = [];

  beforeAll(async () => {
    ({ app } = await createTestApp({ rabbitmqUrl: inject("iyzicoRabbitmqUrl"), outboxIntervalMs: 3_600_000 }));
    db = app.get(PrismaService);
    relay = app.get(OutboxRelay);
    await relay.publishPending(); // önceki dosyalardan kalanlar
    admin = await connect(inject("rabbitmqUrl"));
    const channel = await admin.createChannel();
    await channel.assertQueue(QUEUE, { durable: true });
    await channel.bindQueue(QUEUE, PAYMENTS_EXCHANGE, "payment.#");
    await channel.close();
  });
  beforeEach(async () => {
    const channel = await admin.createChannel();
    await channel.purgeQueue(QUEUE);
    await channel.close();
  });
  afterAll(async () => {
    // Yalnız bu dosyanın yazdığı sahte satırlar: kalırlarsa sonraki dosyaların ölçümlerini bozar.
    await db?.outboxMessage.deleteMany({ where: { id: { in: ids } } });
    await admin?.close();
    await app?.close();
  });

  async function row(attemptId: string, routingKey: string, createdAt: Date, sequence?: number): Promise<string> {
    const id = randomUUID();
    ids.push(id);
    await db.outboxMessage.create({
      data: {
        id,
        attemptId,
        exchange: PAYMENTS_EXCHANGE,
        routingKey,
        type: "PaymentTest",
        payload: { messageId: id, version: 1, sequence, traceId: TRACE, data: { attemptId } },
        createdAt,
      },
    });
    return id;
  }

  const find = (id: string) => db.outboxMessage.findUniqueOrThrow({ where: { id } });

  it("403 alan satır denemesinin sonraki olayını bekletir, diğer denemenin olayları sırayla gider; izin düzelince sırayla gider", async () => {
    const attemptA = randomUUID();
    const attemptB = randomUUID();
    const base = Date.now() - 10_000;
    const a1 = await row(attemptA, REFUSED_KEY, new Date(base));
    const b1 = await row(attemptB, "payment.failed", new Date(base + 1));
    const a2 = await row(attemptA, "payment.succeeded", new Date(base + 2));
    const b2 = await row(attemptB, "payment.succeeded", new Date(base + 3));

    const before = Date.now();
    expect(await relay.publishPending()).toBe(2);

    const refused = await find(a1);
    expect(refused.publishedAt).toBeNull();
    expect(refused.attempts).toBe(1);
    expect(refused.lastError).toContain("ACCESS_REFUSED");
    expect(refused.lastError).not.toContain(TRACE); // yük (payload) değil, yalnız sunucunun sebebi
    expect(refused.nextAttemptAt!.getTime()).toBeGreaterThanOrEqual(before + 4_000);
    expect(refused.nextAttemptAt!.getTime()).toBeLessThanOrEqual(Date.now() + 6_000);

    const held = await find(a2);
    expect(held).toMatchObject({ publishedAt: null, attempts: 0, lastError: null, nextAttemptAt: null });
    expect((await find(b1)).publishedAt).not.toBeNull();
    expect((await find(b2)).publishedAt).not.toBeNull();
    expect((await received([a1, a2, b1, b2])).map((message) => message.properties.messageId)).toEqual([b1, b2]);

    // Bekleme süresi dolmadan tekrar denenmez; satır silinmez, atlanmaz.
    await relay.publishPending();
    expect((await find(a1)).attempts).toBe(1);
    expect((await find(a2)).publishedAt).toBeNull();

    // Ölçümler: bekleyen en eski satırın yaşı ve reddedilip bekleyen satır sayısı.
    expect(relay.refusedCount).toBeGreaterThanOrEqual(1);
    expect(relay.pendingAgeSeconds).toBeGreaterThanOrEqual(9);
    const refusedWhileBlocked = relay.refusedCount!;

    // İzin düzeltilir, bekleme süresi dolar: A'nın iki olayı sırayla gider.
    const original = await iyzicoTopicPermission();
    try {
      await setIyzicoTopicPermission({ ...original, write: "^payment\\.[a-z_-]+$" });
      await db.outboxMessage.update({ where: { id: a1 }, data: { nextAttemptAt: new Date(Date.now() - 1_000) } });
      expect(await relay.publishPending()).toBe(2);
    } finally {
      await setIyzicoTopicPermission(original);
      // RabbitMQ izin kontrolünü kanal başına önbelleğe alır: eski izin, relay yeni kanal açınca geçerli olur.
      await (relay as unknown as { disconnect(): Promise<void> }).disconnect();
    }
    expect((await find(a1)).publishedAt).not.toBeNull();
    expect((await find(a2)).publishedAt).not.toBeNull();
    expect((await received([a1, a2])).map((message) => message.properties.messageId)).toEqual([a1, a2]);
    expect(relay.refusedCount).toBe(refusedWhileBlocked - 1);
  });

  it("tekrar aralığı her redde büyür: 5 sn, 30 sn, 2 dk, 5 dk, sonra 5 dk'da kalır; deneme sınırı yok", async () => {
    const id = await row(randomUUID(), REFUSED_KEY, new Date(Date.now() - 1_000));
    for (const [index, expectedMs] of [5_000, 30_000, 120_000, 300_000, 300_000].entries()) {
      const before = Date.now();
      await relay.publishPending();
      const after = Date.now();
      const current = await find(id);
      expect(current.attempts).toBe(index + 1);
      expect(current.publishedAt).toBeNull();
      expect(current.nextAttemptAt!.getTime()).toBeGreaterThanOrEqual(before + expectedMs - 1_000);
      expect(current.nextAttemptAt!.getTime()).toBeLessThanOrEqual(after + expectedMs + 1_000);
      // Süre dolmuş gibi: bir sonraki tur yeniden dener.
      await db.outboxMessage.update({ where: { id }, data: { nextAttemptAt: new Date(Date.now() - 1_000) } });
    }
    await db.outboxMessage.update({ where: { id }, data: { nextAttemptAt: new Date(Date.now() + 3_600_000) } });
  });

  it("eşzamanlı relay: denemenin ilk satırı başka işlemde kilitliyken (SKIP LOCKED) ikinci satırı onu geçmez", async () => {
    const attemptA = randomUUID();
    const attemptB = randomUUID();
    const base = Date.now() - 5_000;
    const a1 = await row(attemptA, "payment.verifying", new Date(base));
    const a2 = await row(attemptA, "payment.extra_charged", new Date(base + 1));
    const b1 = await row(attemptB, "payment.succeeded", new Date(base + 2));

    // Başka bir relay kopyası a1'i kilitlemiş (yayınlıyor) gibi.
    const other = new pg.Client({ connectionString: inject("databaseUrl").replace(/\?.*$/, "") });
    await other.connect();
    try {
      await other.query("BEGIN");
      await other.query(`SELECT id FROM "iyzico"."outbox_messages" WHERE id = $1 FOR UPDATE`, [a1]);
      await relay.publishPending();
      expect((await find(a2)).publishedAt, "a2, kilitli a1'i geçmemeli").toBeNull();
      expect((await find(b1)).publishedAt).not.toBeNull();
      await other.query("ROLLBACK");
    } finally {
      await other.end();
    }

    await relay.publishPending();
    expect((await find(a1)).publishedAt).not.toBeNull();
    expect((await find(a2)).publishedAt).not.toBeNull();
    expect((await received([a1, a2, b1])).map((message) => message.properties.messageId)).toEqual([b1, a1, a2]);
  });

  it("aynı denemede sıra olayın sequence'ına göredir: created_at aynı ya da ters olsa da küçük sequence önce gider", async () => {
    const attempt = randomUUID();
    const at = new Date(Date.now() - 3_000);
    // Saat geri alınmış gibi: sonraki olayın (sequence 8) created_at'i öncekinden (7) eski.
    const later = await row(attempt, "payment.extra_charged", new Date(at.getTime() - 5), 8);
    const earlier = await row(attempt, "payment.verifying", at, 7);
    const sameMs = await row(attempt, "payment.succeeded", at, 9);

    await relay.publishPending();
    expect((await received([later, earlier, sameMs])).map((message) => message.properties.messageId)).toEqual([earlier, later, sameMs]);
  });

  /** Test kuyruğundaki, verilen satırlara ait mesajlar (geliş sırasıyla). */
  async function received(rowIds: string[]): Promise<GetMessage[]> {
    const channel = await admin.createChannel();
    try {
      const messages: GetMessage[] = [];
      for (let message = await channel.get(QUEUE, { noAck: true }); message; message = await channel.get(QUEUE, { noAck: true })) {
        if (rowIds.includes(message.properties.messageId as string)) {
          messages.push(message);
        }
      }
      return messages;
    } finally {
      await channel.close();
    }
  }
});
