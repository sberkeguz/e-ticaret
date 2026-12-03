import { type INestApplication, Logger } from "@nestjs/common";
import type { ChannelModel } from "amqplib";
import { randomUUID } from "node:crypto";
import { afterAll, afterEach, describe, expect, inject, it, vi } from "vitest";
import { CHARGE_QUEUE, CHARGE_ROUTING_KEY } from "../src/events/charge-requests.consumer.js";
import { OutboxRelay } from "../src/events/outbox-relay.js";
import { PAYMENTS_EXCHANGE, type PaymentEvent, UNROUTED_EXCHANGE, UNROUTED_QUEUE } from "../src/events/payment-events.js";
import { PaymentAttemptService } from "../src/payment/payment-attempt.service.js";
import { PrismaService } from "../src/prisma.service.js";
import { createEmptyVhost, deleteVhost } from "./rabbit-api.js";
import { createTestApp, newKey, newOrderId, paymentRequest } from "./test-app.js";

/** Uygulamanın (ve testin) açtığı her RabbitMQ bağlantısı: sızan (açık kalan) bağlantıyı görmek için. */
const opened = vi.hoisted(() => [] as { url: string; connection: ChannelModel; closed: boolean }[]);
vi.mock("amqplib", async (importOriginal) => {
  const actual = await importOriginal<typeof import("amqplib")>();
  return {
    ...actual,
    connect: async (url: string, ...rest: unknown[]) => {
      const connection = await (actual.connect as (url: string, ...rest: unknown[]) => Promise<ChannelModel>)(url, ...rest);
      const entry = { url, connection, closed: false };
      connection.on("close", () => (entry.closed = true));
      opened.push(entry);
      return connection;
    },
  };
});
const { connect } = await import("amqplib");

const TRACE = "d".repeat(32);

/**
 * Topolojinin sahibi docker/rabbitmq betikleridir; iyzico yalnız pasif kontrol eder (checkExchange /
 * checkQueue), hiçbir şey tanımlamaz. Topoloji yoksa veri kaybı olmaz: olaylar outbox'ta bekler,
 * tüketici bağlantı sızdırmadan yeniden dener; betik çalışınca kendiliğinden düzelir.
 * Her test boş, yeni bir vhost kullanır (paylaşılan "/" topolojisine dokunulmaz).
 */
describe("topoloji yoksa (betik çalışmamış)", () => {
  let app: INestApplication | undefined;
  const vhosts: string[] = [];

  afterEach(async () => {
    await app?.close();
    app = undefined;
  });
  afterAll(async () => {
    for (const vhost of vhosts) {
      await deleteVhost(vhost);
    }
  });

  async function emptyVhost(override: Parameters<typeof createEmptyVhost>[3] = {}) {
    const name = `test-empty-${randomUUID()}`;
    vhosts.push(name);
    return createEmptyVhost(name, inject("rabbitmqUrl"), inject("iyzicoRabbitmqUrl"), override);
  }

  it("ödeme isteği kuyruğu yoksa tüketici bağlantı sızdırmadan yeniden dener, kuyruk gelince dinlemeye başlar", async () => {
    const empty = await emptyVhost();
    const appConnections = () => opened.filter((entry) => entry.url === empty.iyzicoUrl);
    ({ app } = await createTestApp({ rabbitmqUrl: empty.iyzicoUrl, outboxIntervalMs: 3_600_000, chargeConsumer: true }));

    // İlk deneme kuyruğu bulamaz (404): bağlantı kapatılmalı, açık kalmamalı.
    await waitFor(async () => appConnections().length >= 1 && appConnections()[0].closed, 10_000);

    // Betik kuyruğu kurar (yönetici, üretimdeki ayarlarla).
    const admin = await connect(empty.adminUrl);
    try {
      const channel = await admin.createChannel();
      await channel.assertExchange(UNROUTED_EXCHANGE, "fanout", { durable: true });
      await channel.assertExchange(PAYMENTS_EXCHANGE, "topic", { durable: true, alternateExchange: UNROUTED_EXCHANGE });
      await channel.assertQueue(CHARGE_QUEUE, { durable: true });
      await channel.bindQueue(CHARGE_QUEUE, PAYMENTS_EXCHANGE, CHARGE_ROUTING_KEY);
      await waitFor(async () => (await channel.checkQueue(CHARGE_QUEUE)).consumerCount === 1, 20_000);
      await channel.close();
    } finally {
      await admin.close();
    }

    expect(appConnections().length).toBeGreaterThanOrEqual(2);
    expect(appConnections().filter((entry) => !entry.closed), "açık kalan (sızan) bağlantı").toHaveLength(1);
  });

  it("payments exchange'i yoksa olay outbox'ta bekler (hata satıra yazılmaz, satır ertelenmez); exchange gelince gönderilir", async () => {
    const empty = await emptyVhost();
    ({ app } = await createTestApp({ rabbitmqUrl: empty.iyzicoUrl, outboxIntervalMs: 3_600_000 }));
    const relay = app.get(OutboxRelay);
    const db = app.get(PrismaService);
    const payments = app.get(PaymentAttemptService);
    const outboxFor = async (attemptId: string) =>
      (await db.outboxMessage.findMany()).filter((row) => (row.payload as unknown as PaymentEvent).data?.attemptId === attemptId);

    // Başka test dosyasından kalan satır gibi: daha eski olduğu için önce o gönderilir.
    await payments.start(newKey(), TRACE, paymentRequest(newOrderId(), 17));
    const paid = (await payments.start(newKey(), TRACE, paymentRequest(newOrderId(), 18))).view;
    expect(await relay.publishPending()).toBe(0);
    const [waiting] = await outboxFor(paid.attemptId);
    expect(waiting).toMatchObject({ publishedAt: null, nextAttemptAt: null });
    // Bağlantı kapatıldı: bir sonraki tur yeniden bağlanır.
    const relayConnections = opened.filter((entry) => entry.url === empty.iyzicoUrl);
    expect(relayConnections.length).toBeGreaterThanOrEqual(1);
    await waitFor(async () => relayConnections.every((entry) => entry.closed), 5_000);

    const admin = await connect(empty.adminUrl);
    try {
      const channel = await admin.createChannel();
      await channel.assertExchange(UNROUTED_EXCHANGE, "fanout", { durable: true });
      await channel.assertQueue(UNROUTED_QUEUE, { durable: true });
      await channel.bindQueue(UNROUTED_QUEUE, UNROUTED_EXCHANGE, "");
      await channel.assertExchange(PAYMENTS_EXCHANGE, "topic", { durable: true, alternateExchange: UNROUTED_EXCHANGE });
      const queue = "test.missing.payment-events";
      await channel.assertQueue(queue, { durable: true });
      await channel.bindQueue(queue, PAYMENTS_EXCHANGE, "payment.#");

      expect(await relay.publishPending()).toBeGreaterThanOrEqual(1);
      const [sent] = await outboxFor(paid.attemptId);
      expect(sent.publishedAt).not.toBeNull();
      const ids: unknown[] = []; // eski satırların olayları da aynı kuyruğa düşer
      for (let message = await channel.get(queue, { noAck: true }); message; message = await channel.get(queue, { noAck: true })) {
        ids.push(message.properties.messageId);
      }
      expect(ids.filter((id) => id === sent.id)).toHaveLength(1);
      await channel.close();
    } finally {
      await admin.close();
    }
  });

  it("payments'i kontrol izni yoksa (checkExchange 403) bu kurulum sorunudur: satırlar ertelenmez, hata satıra yazılmaz", async () => {
    // RabbitMQ 4'te pasif kontrol de izin ister (adda write ya da read). Yanlış kurulmuş izni taklit eder.
    const empty = await emptyVhost({ write: "^$" });
    const admin = await connect(empty.adminUrl);
    try {
      const channel = await admin.createChannel();
      await channel.assertExchange(UNROUTED_EXCHANGE, "fanout", { durable: true });
      await channel.assertExchange(PAYMENTS_EXCHANGE, "topic", { durable: true, alternateExchange: UNROUTED_EXCHANGE });
      await channel.close();
    } finally {
      await admin.close();
    }
    ({ app } = await createTestApp({ rabbitmqUrl: empty.iyzicoUrl, outboxIntervalMs: 3_600_000 }));
    const relay = app.get(OutboxRelay);
    const db = app.get(PrismaService);
    const paid = (await app.get(PaymentAttemptService).start(newKey(), TRACE, paymentRequest(newOrderId(), 19))).view;
    const warn = vi.spyOn(Logger.prototype, "warn");
    try {
      expect(await relay.publishPending()).toBe(0);
      expect(warn.mock.calls.some(([message]) => String(message).includes("403"))).toBe(true);
    } finally {
      warn.mockRestore();
    }
    const rows = (await db.outboxMessage.findMany()).filter(
      (row) => (row.payload as unknown as PaymentEvent).data?.attemptId === paid.attemptId,
    );
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({ publishedAt: null, nextAttemptAt: null, lastError: null, attempts: 0 });
    // Bu satır "/"da (doğru kurulumda) sonraki dosyaların relay'iyle gönderilir; burada silinmez.
  });
});

async function waitFor(condition: () => Promise<boolean>, timeoutMs: number): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (!(await condition())) {
    if (Date.now() > deadline) {
      throw new Error("Koşul zamanında sağlanmadı");
    }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
}
