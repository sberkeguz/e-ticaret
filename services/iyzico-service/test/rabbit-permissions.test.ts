import { type INestApplication, Logger } from "@nestjs/common";
import { type Channel, type ChannelModel, type ConfirmChannel, connect } from "amqplib";
import { randomUUID } from "node:crypto";
import { afterAll, beforeAll, describe, expect, inject, it, vi } from "vitest";
import { CHARGE_QUEUE, CHARGE_ROUTING_KEY, type ChargeRequested } from "../src/events/charge-requests.consumer.js";
import { OutboxRelay } from "../src/events/outbox-relay.js";
import { PAYMENTS_EXCHANGE, type PaymentEvent } from "../src/events/payment-events.js";
import { PaymentAttemptService } from "../src/payment/payment-attempt.service.js";
import { PrismaService } from "../src/prisma.service.js";
import { createTestApp, newKey, newOrderId, paymentBody, paymentRequest } from "./test-app.js";

const TRACE = "e".repeat(32);
const EVENTS_QUEUE = "test.permissions.payment-events";
const FORGED_QUEUE = "test.permissions.forged-commands";
const BACKEND_QUEUE = "backend.payment-events";
const CARGO_EXCHANGE = "cargo";
/** Betiklerin kurduğu, iyzico'nun silemeyeceği ve yeniden tanımlayamayacağı paylaşılan adlar. */
const SHARED_EXCHANGES = [
  { name: "payments", type: "topic" },
  { name: "payments.unrouted", type: "fanout" },
  { name: "cargo", type: "topic" },
  { name: "cargo.unrouted", type: "fanout" },
  { name: "cargo.dlx", type: "direct" },
  { name: "cargo.retry", type: "direct" },
] as const;
const SHARED_QUEUES = [
  CHARGE_QUEUE,
  "payments.unrouted",
  "backend.payment-events",
  "backend.payment-events.dlq",
  "backend.payment-events.retry.1",
  "backend.shipment-events",
  "cargo.unrouted",
  "cargo.shipment-requests",
  "cargo.shipment-requests.dlq",
];

/**
 * iyzico-service, init-app-users.sh'nin kurduğu dar izinli "iyzico" kullanıcısıyla çalışır:
 * kendi işini (olay yayını, 2D komut tüketimi) yapabilir, dışındaki her şey RabbitMQ tarafından
 * 403 ACCESS_REFUSED ile reddedilir. Hazırlık ve doğrulama yönetici bağlantısıyla yapılır.
 */
describe("RabbitMQ izinleri (iyzico kullanıcısı)", () => {
  let app: INestApplication;
  let payments: PaymentAttemptService;
  let db: PrismaService;
  let relay: OutboxRelay;
  let admin: ChannelModel;
  let iyzicoUser: ChannelModel;

  beforeAll(async () => {
    // Uygulama yalnızca iyzico kullanıcısıyla bağlanır; zamanlayıcı yavaş, relay'i elle tetikliyoruz.
    ({ app } = await createTestApp({
      rabbitmqUrl: inject("iyzicoRabbitmqUrl"),
      outboxIntervalMs: 3_600_000,
      chargeConsumer: true,
    }));
    payments = app.get(PaymentAttemptService);
    db = app.get(PrismaService);
    relay = app.get(OutboxRelay);
    await relay.publishPending(); // önceki dosyalardan kalan olayları boşaltır (topolojiyi betikler kurar)

    admin = await connect(inject("rabbitmqUrl"));
    const channel = await admin.createChannel();
    await channel.assertQueue(EVENTS_QUEUE, { durable: true });
    await channel.bindQueue(EVENTS_QUEUE, PAYMENTS_EXCHANGE, "payment.#");
    await channel.purgeQueue(EVENTS_QUEUE);
    await channel.assertQueue(FORGED_QUEUE, { durable: true });
    await channel.bindQueue(FORGED_QUEUE, PAYMENTS_EXCHANGE, CHARGE_ROUTING_KEY);
    // Hedefler gerçekten var: reddin "yok" (404) değil "izin yok" (403) olduğu görülsün.
    // Paylaşılan bütün topolojiyi betikler (init-cargo-user.sh, init-app-users.sh) kurar; burada yalnız kontrol.
    for (const { name } of SHARED_EXCHANGES) {
      await channel.checkExchange(name);
    }
    for (const queue of SHARED_QUEUES) {
      await channel.checkQueue(queue);
    }
    await channel.close();

    iyzicoUser = await connect(inject("iyzicoRabbitmqUrl"));
    iyzicoUser.on("error", () => undefined);
  });
  afterAll(async () => {
    await iyzicoUser?.close().catch(() => undefined);
    await admin?.close();
    await app?.close();
  });

  describe("izin verilenler", () => {
    it("outbox, payment.succeeded olayını iyzico kullanıcısıyla yayınlar; olay backend tarafındaki kuyruğa ulaşır", async () => {
      const paid = (await payments.start(newKey(), TRACE, paymentRequest(newOrderId(), 31))).view;

      expect(await relay.publishPending()).toBeGreaterThanOrEqual(1);

      const row = (await outboxFor(paid.attemptId))[0];
      expect(row.publishedAt).not.toBeNull();
      const message = await receiveFor(EVENTS_QUEUE, paid.attemptId);
      expect(message.fields.routingKey).toBe("payment.succeeded");
      expect(message.properties.messageId).toBe(row.id);
    });

    it("payments exchange'ini ve iyzico.charge-requests kuyruğunu pasif kontrol edebilir (tanımlamadan)", async () => {
      const channel = await iyzicoUser.createChannel();
      try {
        await channel.checkExchange(PAYMENTS_EXCHANGE);
        expect((await channel.checkQueue(CHARGE_QUEUE)).queue).toBe(CHARGE_QUEUE);
      } finally {
        await channel.close();
      }
    });

    it("ChargeRequestsConsumer, yöneticinin (backend yerine) yayınladığı 2D komutunu tüketir ve ödemeyi yapar", async () => {
      await waitFor(async () => (await withAdminChannel((channel) => channel.checkQueue(CHARGE_QUEUE))).consumerCount > 0);
      const command: ChargeRequested = {
        type: "ChargeRequested",
        version: 1,
        attemptId: randomUUID(),
        idempotencyKey: newKey(),
        deadline: new Date(Date.now() + 50_000).toISOString(),
        request: paymentBody(newOrderId(), 27),
      };

      await withAdminChannel(async (channel) => {
        channel.publish(PAYMENTS_EXCHANGE, CHARGE_ROUTING_KEY, Buffer.from(JSON.stringify(command)), { persistent: true });
      });

      await waitFor(async () => (await db.paymentAttempt.findUnique({ where: { id: command.attemptId } }))?.status === "SUCCEEDED");
      await waitFor(async () => (await withAdminChannel((channel) => channel.checkQueue(CHARGE_QUEUE))).messageCount === 0);
    });
  });

  describe("reddedilenler (kanal 403 ACCESS_REFUSED ile kapanır)", () => {
    it("payments exchange'ine commands.payment.charge yayınlayamaz (sahte ödeme komutu)", async () => {
      await withAdminChannel((channel) => channel.purgeQueue(FORGED_QUEUE)); // yöneticinin tüketici testindeki komutu
      await expectRefused((channel) => publishConfirmed(channel, PAYMENTS_EXCHANGE, CHARGE_ROUTING_KEY));
      expect((await withAdminChannel((channel) => channel.checkQueue(FORGED_QUEUE))).messageCount).toBe(0);
    });

    it("varsayılan exchange (\"\") üzerinden backend.payment-events kuyruğuna yazamaz", async () => {
      // Betik kuyruğu payments'a (payment.#) bağlar: önceki testlerin olayları burada birikir, kimse tüketmez.
      const before = (await withAdminChannel((channel) => channel.checkQueue(BACKEND_QUEUE))).messageCount;
      await expectRefused((channel) => publishConfirmed(channel, "", BACKEND_QUEUE));
      expect((await withAdminChannel((channel) => channel.checkQueue(BACKEND_QUEUE))).messageCount).toBe(before);
    });

    it("cargo exchange'ine shipment.x yayınlayamaz", async () => {
      await expectRefused((channel) => publishConfirmed(channel, CARGO_EXCHANGE, "shipment.x"));
    });

    it("backend.payment-events kuyruğundan mesaj alamaz (basicGet)", async () => {
      await expectRefused((channel) => channel.get(BACKEND_QUEUE, { noAck: false }));
    });

    it("kendi adları dışında kuyruk tanımlayamaz (evil)", async () => {
      await expectRefused((channel) => channel.assertQueue("evil", { durable: true }));
      await expect(withAdminChannel((channel) => channel.checkQueue("evil"))).rejects.toMatchObject({ code: 404 });
    });

    describe.each(SHARED_EXCHANGES)("paylaşılan exchange $name", ({ name, type }) => {
      it("silinemez", async () => {
        await expectRefused((channel) => channel.deleteExchange(name));
        await withAdminChannel((channel) => channel.checkExchange(name));
      });
      it("etkin olarak tanımlanamaz (assertExchange)", async () => {
        await expectRefused((channel) => channel.assertExchange(name, type, { durable: true }));
      });
    });

    describe.each(SHARED_QUEUES)("paylaşılan kuyruk %s", (queue) => {
      it("silinemez; içindeki mesajlar yerinde kalır", async () => {
        const before = (await withAdminChannel((channel) => channel.checkQueue(queue))).messageCount;
        await expectRefused((channel) => channel.deleteQueue(queue));
        expect((await withAdminChannel((channel) => channel.checkQueue(queue))).messageCount).toBe(before);
      });
      it("etkin olarak tanımlanamaz (assertQueue)", async () => {
        await expectRefused((channel) => channel.assertQueue(queue, { durable: true }));
      });
    });

    it("iyzico.charge-requests kuyruğunu payment.# ile bağlayamaz (olayları kendi kuyruğuna çekemez)", async () => {
      await expectRefused((channel) => channel.bindQueue(CHARGE_QUEUE, PAYMENTS_EXCHANGE, "payment.#"));
    });
  });

  it("yayın 403 ile reddedilirse veri kaybolmaz: outbox satırı gönderilmemiş kalır, sunucunun sebebi satıra yazılır", async () => {
    const id = randomUUID();
    const attemptId = randomUUID();
    const payload = { version: 1, traceId: TRACE, data: { attemptId } };
    await db.outboxMessage.create({
      data: { id, attemptId, exchange: PAYMENTS_EXCHANGE, routingKey: CHARGE_ROUTING_KEY, type: "ChargeRequested", payload, createdAt: new Date() },
    });
    await withAdminChannel((channel) => channel.purgeQueue(FORGED_QUEUE));
    const warn = vi.spyOn(Logger.prototype, "warn");
    try {
      // Dönen sayıya bakılmaz: reddedilen satır artık başka (ör. önceki dosyalardan kalan) satırları bekletmez.
      await relay.publishPending();

      const row = await db.outboxMessage.findUniqueOrThrow({ where: { id } });
      expect(row.publishedAt).toBeNull();
      // Kanalın kapanma sebebi (403 ACCESS_REFUSED) satıra yazılır; satır bir süre sonra tekrar denenir.
      expect(row.lastError).toContain("ACCESS_REFUSED");
      expect(row.nextAttemptAt).not.toBeNull();
      expect(row.attempts).toBe(1);
      expect(warn.mock.calls.some(([message]) => String(message).includes("ACCESS_REFUSED"))).toBe(true);
      expect((await withAdminChannel((channel) => channel.checkQueue(FORGED_QUEUE))).messageCount).toBe(0);
    } finally {
      warn.mockRestore();
      // Yalnızca bu testin yazdığı sahte satır: kalırsa sonraki dosyaların yayın turlarını da düşürür.
      await db.outboxMessage.delete({ where: { id } });
    }

    // Relay yeni kanalla devam eder, gerçek olaylar yine gider.
    const paid = (await payments.start(newKey(), TRACE, paymentRequest(newOrderId(), 33))).view;
    expect(await relay.publishPending()).toBeGreaterThanOrEqual(1);
    expect((await outboxFor(paid.attemptId))[0].publishedAt).not.toBeNull();
  });

  /**
   * İşlemi iyzico kullanıcısının yeni bir kanalında çalıştırır ve sunucunun kanalı
   * 403 ACCESS_REFUSED ile kapattığını doğrular.
   */
  async function expectRefused(action: (channel: ConfirmChannel) => unknown): Promise<void> {
    const channel = await iyzicoUser.createConfirmChannel();
    const closed = new Promise<Error & { code?: number }>((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error("Kanal kapanmadı: işlem reddedilmedi")), 5_000);
      channel.once("error", (error: Error & { code?: number }) => {
        clearTimeout(timer);
        resolve(error);
      });
    });
    await Promise.resolve()
      .then(() => action(channel))
      .catch(() => undefined); // RPC'nin reddi de gelir; asıl kanıt kanalın kapanma sebebi
    const error = await closed;
    expect(error.code).toBe(403);
    expect(error.message).toContain("ACCESS_REFUSED");
  }

  async function publishConfirmed(channel: ConfirmChannel, exchange: string, routingKey: string): Promise<void> {
    channel.publish(exchange, routingKey, Buffer.from("{}"), { persistent: true });
    await channel.waitForConfirms();
  }

  async function withAdminChannel<T>(work: (channel: Channel) => Promise<T>): Promise<T> {
    const channel = await admin.createChannel();
    channel.on("error", () => undefined);
    try {
      return await work(channel);
    } finally {
      await channel.close().catch(() => undefined);
    }
  }

  async function outboxFor(attemptId: string) {
    const rows = await db.outboxMessage.findMany({ orderBy: { createdAt: "asc" } });
    return rows.filter((row) => (row.payload as unknown as PaymentEvent).data?.attemptId === attemptId);
  }

  async function receiveFor(queue: string, attemptId: string) {
    return withAdminChannel(async (channel) => {
      for (let i = 0; i < 50; i++) {
        const message = await channel.get(queue, { noAck: true });
        if (message && (JSON.parse(message.content.toString()) as PaymentEvent).data.attemptId === attemptId) {
          return message;
        }
        if (!message) {
          await new Promise((resolve) => setTimeout(resolve, 100));
        }
      }
      throw new Error("Mesaj gelmedi");
    });
  }
});

async function waitFor(condition: () => Promise<boolean>, timeoutMs = 10_000): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (!(await condition())) {
    if (Date.now() > deadline) {
      throw new Error("Koşul zamanında sağlanmadı");
    }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
}
