import type { INestApplication } from "@nestjs/common";
import { plainToInstance } from "class-transformer";
import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { CreatePaymentRequest, type PaymentAttemptView, type ThreeDSCallback } from "../src/api/payment.dto.js";
import { AttemptStore } from "../src/attempt/attempt.store.js";
import { type ChargeRequested, ChargeRequestsConsumer } from "../src/events/charge-requests.consumer.js";
import type { PaymentEvent } from "../src/events/payment-events.js";
import { PaymentAttemptService } from "../src/payment/payment-attempt.service.js";
import { Reconciler } from "../src/payment/reconciler.js";
import { PrismaService } from "../src/prisma.service.js";
import { type ChargeOutcome, ProviderNoAnswerError } from "../src/provider/iyzico.gateway.js";
import type { FakeIyzicoGateway } from "./fake-iyzico.gateway.js";
import { createTestApp, newKey, newOrderId, paymentBody, paymentRequest } from "./test-app.js";

const TRACE = "a".repeat(32);

/**
 * QA: izlenen Ödeme Formu (Y4) ve belirsiz form sonucu (Y5) için kırma denemeleri.
 * Eşzamanlılık, tekrar gelen dönüş, iyzico zaman aşımı, olay sırası, kuyruk yolu, migration backfill.
 */
describe("QA: izlenen Ödeme Formu ve form mutabakatı", () => {
  let app: INestApplication;
  let iyzico: FakeIyzicoGateway;
  let store: AttemptStore;
  let db: PrismaService;
  let reconciler: Reconciler;
  let payments: PaymentAttemptService;
  let consumer: ChargeRequestsConsumer;

  beforeAll(async () => {
    ({ app, iyzico } = await createTestApp());
    store = app.get(AttemptStore);
    db = app.get(PrismaService);
    reconciler = app.get(Reconciler);
    payments = app.get(PaymentAttemptService);
    consumer = app.get(ChargeRequestsConsumer);
  });
  afterAll(async () => {
    await clearAllWatches();
    await app.close();
  });
  beforeEach(async () => {
    iyzico.reset();
    // Önceki testlerin izlenen formları bu testin mutabakat turuna karışmasın.
    await clearAllWatches();
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });

  // ------------------------------------------------------------------ yardımcılar

  async function clearAllWatches(): Promise<void> {
    await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = NULL WHERE form_watch_until IS NOT NULL`;
  }

  async function startForm(orderId: number, amount = 30): Promise<PaymentAttemptView> {
    const { card: _card, ...body } = paymentBody(orderId, amount);
    const request = plainToInstance(CreatePaymentRequest, { ...body, mode: "checkout-form" });
    return (await payments.start(newKey(), TRACE, request)).view;
  }

  /** A formu açılır, B formu onun yerine geçer: A FAILED + izleniyor. */
  async function supersededForm(orderId = newOrderId()): Promise<{ orderId: number; a: PaymentAttemptView; b: PaymentAttemptView }> {
    iyzico.checkoutFormResult = "UNCERTAIN";
    const a = await startForm(orderId);
    const b = await startForm(orderId);
    const watched = await store.get(a.attemptId);
    expect(watched.status).toBe("FAILED");
    expect(watched.formWatchUntil).not.toBeNull();
    return { orderId, a, b };
  }

  async function events(attemptId: string): Promise<PaymentEvent[]> {
    const rows = await db.outboxMessage.findMany({ orderBy: { createdAt: "asc" } });
    return rows
      .map((row) => row.payload as unknown as PaymentEvent)
      .filter((payload) => payload.data.attemptId === attemptId);
  }

  async function eventTypes(attemptId: string): Promise<string[]> {
    return (await events(attemptId)).map((event) => event.type);
  }

  async function settled<T>(work: Promise<T>): Promise<T | Error> {
    return work.catch((error: unknown) => error as Error);
  }

  function paidOutcome(attemptId: string): ChargeOutcome {
    return { result: "PAID", iyzicoPaymentId: `cf-pay-${attemptId}`, message: null };
  }

  const notFilled: ChargeOutcome = { result: "UNCERTAIN", iyzicoPaymentId: null, message: "test: form doldurulmadı" };

  // ------------------------------------------------------------------ 1. eşzamanlılık

  describe("eşzamanlılık", () => {
    it("aynı sipariş için aynı anda iki yeni form: siparişte tek bekleyen form kalır, iptal edilen her form izlenir", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      iyzico.delayMs = 150;
      const orderId = newOrderId();
      const a = await startForm(orderId);

      const results = await Promise.all([settled(startForm(orderId)), settled(startForm(orderId))]);

      const created = results.filter((r): r is PaymentAttemptView => !(r instanceof Error));
      const rejected = results.filter((r): r is Error => r instanceof Error);
      expect(created.length).toBeGreaterThanOrEqual(1);
      for (const error of rejected) {
        expect((error as { status?: number }).status).toBe(409);
      }
      const rows = await db.paymentAttempt.findMany({ where: { orderId: BigInt(orderId) } });
      expect(rows.filter((r) => r.status === "AWAITING_3DS")).toHaveLength(1);
      for (const row of rows.filter((r) => r.status === "FAILED")) {
        expect(row.checkoutToken).not.toBeNull();
        expect(row.formWatchUntil).not.toBeNull(); // iptal edilen hiçbir form izlemesiz kalmaz
      }
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed"]);
      expect(iyzico.charges).toBe(0);
    });

    it("mutabakat turu ile yeni denemenin ön kontrolü aynı ödenmiş izlenen formu aynı anda işler: tek geçiş, tek PaymentSucceeded", async () => {
      const { orderId, a } = await supersededForm();
      iyzico.checkoutFormResult = "PAID";
      iyzico.delayMs = 200;

      const [, second] = await Promise.all([settled(reconciler.runOnce()), settled(startForm(orderId))]);

      expect(second).toBeInstanceOf(Error);
      expect((second as { status?: number }).status).toBe(409);
      const paid = await store.get(a.attemptId);
      expect(paid.status).toBe("SUCCEEDED");
      expect(paid.formWatchUntil).toBeNull();
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
      const history = await store.events(a.attemptId);
      expect(history.filter((h) => h.toStatus === "SUCCEEDED")).toHaveLength(1);
    });

    it("izlenen formun aynı token'lı dönüşü aynı anda iki kez gelir: tek geçiş, tek PaymentSucceeded", async () => {
      const { a } = await supersededForm();
      iyzico.checkoutFormResult = "PAID";
      iyzico.delayMs = 200;
      const token = `cf-${a.attemptId}`;

      const results = await Promise.all([
        settled(payments.completeCheckoutForm(a.attemptId, { token })),
        settled(payments.completeCheckoutForm(a.attemptId, { token })),
      ]);

      for (const result of results) {
        expect(result).not.toBeInstanceOf(Error);
        expect((result as PaymentAttemptView).status).toBe("SUCCEEDED");
      }
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);

      // Sonradan üçüncü kez gelirse iyzico'ya bile sorulmaz.
      const retrievesBefore = iyzico.checkoutFormRetrieves;
      expect((await payments.completeCheckoutForm(a.attemptId, { token })).status).toBe("SUCCEEDED");
      expect(iyzico.checkoutFormRetrieves).toBe(retrievesBefore);
    });

    it("KIRMIZI: izleme bitişi (endFormWatch) ile geç gelen ödenmiş form dönüşü yarışırsa ödeme kaybolmaz", async () => {
      const { a } = await supersededForm();
      const tokenA = `cf-${a.attemptId}`;
      await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = now() - interval '1 minute' WHERE id = ${a.attemptId}::uuid`;

      // Dönüşün form sorgusu yavaş (müşteri formu son anda ödedi); mutabakatın sorgusu hızlı ve "ödenmemiş".
      let release!: () => void;
      const gate = new Promise<void>((resolve) => (release = resolve));
      let callbackAsked!: () => void;
      const asked = new Promise<void>((resolve) => (callbackAsked = resolve));
      let first = true;
      vi.spyOn(iyzico, "retrieveCheckoutForm").mockImplementation(async (expected, token) => {
        if (token === tokenA && first) {
          first = false;
          callbackAsked();
          await gate;
          return paidOutcome(expected.attemptId);
        }
        return notFilled;
      });
      vi.spyOn(iyzico, "inquire").mockResolvedValue({ result: "NOT_FOUND", iyzicoPaymentId: null, message: "5087" });

      const late = settled(payments.completeCheckoutForm(a.attemptId, { token: tokenA }));
      await asked;
      await reconciler.runOnce(); // izleme biter: formWatchUntil = NULL
      release();
      const result = await late;

      // Beklenen: iyzico "PAID" dedi; deneme SUCCEEDED (ya da VERIFYING) olur ve olay yayınlanır.
      expect(result).not.toBeInstanceOf(Error);
      const after = await store.get(a.attemptId);
      expect(["SUCCEEDED", "VERIFYING"]).toContain(after.status);
      expect(after.iyzicoPaymentId).toBe(`cf-pay-${a.attemptId}`);
      const types = await eventTypes(a.attemptId);
      expect(types.some((t) => t === "PaymentSucceeded" || t === "PaymentVerifying")).toBe(true);
    });
  });

  describe("izleme bittikten sonra gelen dönüş", () => {
    it("KIRMIZI: izlemesi biten (iyzico 'kayıt yok' demiş) formun geç dönüşü iyzico'ya sorulur; ödenmişse kaybolmaz", async () => {
      const { a } = await supersededForm();
      iyzico.inquiryResult = "NOT_FOUND";
      await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = now() - interval '1 minute' WHERE id = ${a.attemptId}::uuid`;
      await reconciler.runOnce();
      expect((await store.get(a.attemptId)).formWatchUntil).toBeNull(); // izleme bitti

      // Müşteri formu son anda ödemişti (3D adımı uzun sürdü); iyzico'nun dönüşü şimdi geliyor.
      iyzico.checkoutFormResult = "PAID";
      const retrievesBefore = iyzico.checkoutFormRetrieves;
      const view = await payments.completeCheckoutForm(a.attemptId, { token: `cf-${a.attemptId}` });

      expect(iyzico.checkoutFormRetrieves).toBe(retrievesBefore + 1);
      expect(["SUCCEEDED", "VERIFYING"]).toContain(view.status);
    });
  });

  // ------------------------------------------------------------------ ikinci para çekimi

  describe("aynı sipariş için ikinci çekim", () => {
    it("KIRMIZI: izlenen form geç ödenip SUCCEEDED olduktan sonra siparişin bekleyen kartlı 3D denemesi confirm göndermez", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const form = await startForm(orderId, 30);
      const card3d = (await payments.start(newKey(), TRACE, paymentRequest(orderId, 30, true))).view;
      expect(card3d.status).toBe("AWAITING_3DS");
      expect((await store.get(form.attemptId)).formWatchUntil).not.toBeNull();

      iyzico.checkoutFormResult = "PAID"; // müşteri eski sekmedeki formu ödedi
      expect((await payments.completeCheckoutForm(form.attemptId, { token: `cf-${form.attemptId}` })).status).toBe("SUCCEEDED");

      // Müşteri diğer sekmede SMS'i de onaylıyor: sipariş zaten ödendi, ikinci çekim isteği gitmemeli.
      const callback: ThreeDSCallback = {
        status: "success", paymentId: card3d.iyzicoPaymentId ?? undefined, conversationData: "data",
        conversationId: card3d.attemptId, mdStatus: "1", signature: "imza",
      };
      await settled(payments.completeThreeDS(card3d.attemptId, callback));

      expect(iyzico.threeDSCompletions).toBe(0);
      expect((await store.get(card3d.attemptId)).status).toBe("FAILED");
    });
  });

  // ------------------------------------------------------------------ 3. iyzico zaman aşımı (ProviderNoAnswerError)

  describe("iyzico cevap vermiyor (ProviderNoAnswerError)", () => {
    it("ön kontrolde form sorgusu zaman aşımına uğrarsa 502; eski form ve sipariş dokunulmaz", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const a = await startForm(orderId);
      vi.spyOn(iyzico, "retrieveCheckoutForm").mockRejectedValue(new ProviderNoAnswerError("test: zaman aşımı"));

      const second = await settled(startForm(orderId));

      expect((second as { status?: number }).status).toBe(502);
      const old = await store.get(a.attemptId);
      expect(old.status).toBe("AWAITING_3DS");
      expect(old.formWatchUntil).toBeNull();
      expect(await db.paymentAttempt.count({ where: { orderId: BigInt(orderId) } })).toBe(1);
      expect(await eventTypes(a.attemptId)).toEqual([]);
    });

    it("izlenen formun sorgusu zaman aşımına uğrarsa izleme sürer, olay yazılmaz; sonraki turda ödenmişse SUCCEEDED", async () => {
      const { a } = await supersededForm();
      const spy = vi.spyOn(iyzico, "retrieveCheckoutForm").mockRejectedValue(new ProviderNoAnswerError("test: zaman aşımı"));

      await reconciler.runOnce();

      let row = await store.get(a.attemptId);
      expect(row.status).toBe("FAILED");
      expect(row.formWatchUntil).not.toBeNull();
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed"]);

      spy.mockImplementation(async (expected) => paidOutcome(expected.attemptId));
      await reconciler.runOnce();
      row = await store.get(a.attemptId);
      expect(row.status).toBe("SUCCEEDED");
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
    });

    it("izleme süresi dolmuş formda inquire zaman aşımına uğrarsa izleme bırakılmaz", async () => {
      const { a } = await supersededForm();
      await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = now() - interval '1 minute' WHERE id = ${a.attemptId}::uuid`;
      vi.spyOn(iyzico, "inquire").mockRejectedValue(new ProviderNoAnswerError("test: zaman aşımı"));

      await reconciler.runOnce();

      const row = await store.get(a.attemptId);
      expect(row.status).toBe("FAILED");
      expect(row.formWatchUntil).not.toBeNull();
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed"]);
    });

    it("ömrü dolan bekleyen formda inquire zaman aşımına uğrarsa form AWAITING_3DS kalır, FAILED olmaz", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const a = await startForm(newOrderId());
      await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET created_at = now() - interval '40 minutes',
          updated_at = now() - interval '40 minutes' WHERE id = ${a.attemptId}::uuid`;
      vi.spyOn(iyzico, "inquire").mockRejectedValue(new ProviderNoAnswerError("test: zaman aşımı"));

      await reconciler.runOnce();

      expect((await store.get(a.attemptId)).status).toBe("AWAITING_3DS");
      expect(await eventTypes(a.attemptId)).toEqual([]);
    });

    it("izlenen formun geç dönüşünde sorgu zaman aşımına uğrarsa FAILED görünür ama izleme sürer (para kaybolmaz)", async () => {
      const { a } = await supersededForm();
      const spy = vi.spyOn(iyzico, "retrieveCheckoutForm").mockRejectedValue(new ProviderNoAnswerError("test: zaman aşımı"));

      const view = await payments.completeCheckoutForm(a.attemptId, { token: `cf-${a.attemptId}` });

      expect(view.status).toBe("FAILED");
      expect((await store.get(a.attemptId)).formWatchUntil).not.toBeNull();
      spy.mockImplementation(async (expected) => paidOutcome(expected.attemptId));
      await reconciler.runOnce();
      expect((await store.get(a.attemptId)).status).toBe("SUCCEEDED");
    });
  });

  // ------------------------------------------------------------------ 5. olay sırası

  describe("olay sırası", () => {
    it("aynı deneme için PaymentFailed sonra PaymentSucceeded: sequence kesin artar, olaylar doğru sırada", async () => {
      const { a } = await supersededForm();
      iyzico.checkoutFormResult = "PAID";
      await reconciler.runOnce();

      const list = await events(a.attemptId);
      expect(list.map((e) => e.type)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
      expect(list[1]!.sequence).toBeGreaterThan(list[0]!.sequence);
      expect(Date.parse(list[1]!.occurredAt)).toBeGreaterThanOrEqual(Date.parse(list[0]!.occurredAt));
      expect(list[1]!.data.failureReason).toBeNull(); // eski "yerine yeni deneme" sebebi taşınmaz
      expect(list[1]!.data.iyzicoPaymentId).toBe(`cf-pay-${a.attemptId}`);
      // Sıra numarası geçmiş satırının numarasıdır: endFormWatch gibi olaysız notlar sırayı bozmaz.
      const history = await store.events(a.attemptId);
      const ids = history.map((h) => Number(h.id));
      expect(ids).toEqual([...ids].sort((x, y) => x - y));
    });

    it("izlenen form + siparişte başka aktif deneme + paymentId'li belirsiz sonuç: PaymentExtraCharged, izleme sürer, aktif deneme bitince VERIFYING", async () => {
      const { a, b } = await supersededForm();
      iyzico.checkoutFormResult = "UNCERTAIN";
      iyzico.uncertainFormHasPaymentId = true;
      // B (AWAITING_3DS) aktif: "tek aktif deneme" indeksi A'nın VERIFYING'e geçmesine izin vermez.
      vi.spyOn(iyzico, "retrieveCheckoutForm").mockImplementation(async (expected) =>
        expected.attemptId === a.attemptId
          ? { result: "UNCERTAIN", iyzicoPaymentId: `cf-pay-${a.attemptId}`, message: "fraud incelemesi" }
          : notFilled);

      await reconciler.runOnce();
      let row = await store.get(a.attemptId);
      expect(row.status).toBe("FAILED");
      expect(row.formWatchUntil).not.toBeNull();

      await store.move(b.attemptId, "AWAITING_3DS", { to: "FAILED", note: "test: B kapandı", failureReason: "test" });
      await reconciler.runOnce();
      row = await store.get(a.attemptId);
      expect(row.status).toBe("VERIFYING");
      expect(row.iyzicoPaymentId).toBe(`cf-pay-${a.attemptId}`);
      // Engelli turda PaymentExtraCharged bir kez yayınlandı (siparişe sayılamayan olası çekim), sonra VERIFYING.
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentExtraCharged", "PaymentVerifying"]);
    });
  });

  // ------------------------------------------------------------------ 6. findWatchedForms(50) açlığı

  describe("izlenen form birikimi", () => {
    it("KIRMIZI: sonucu kesinleşmeyen 50 eski izlenen form, yeni izlenen ödenmiş formu mutabakattan aç bırakır", async () => {
      const staleIds: string[] = [];
      const longAgo = new Date(Date.now() - 3 * 60 * 60_000);
      const rows = Array.from({ length: 50 }, () => {
        const id = randomUUID();
        staleIds.push(id);
        return {
          id, orderId: BigInt(newOrderId()), idempotencyKey: newKey(), requestHash: "q".repeat(64), amount: "10.00",
          currency: "TRY", threeDS: true, status: "FAILED" as const, checkoutToken: `stale-${id}`,
          formWatchUntil: new Date(longAgo.getTime() + 35 * 60_000), failureReason: "Yerine yeni bir deneme başladı.",
          traceId: TRACE, createdAt: longAgo, updatedAt: longAgo,
        };
      });
      await db.paymentAttempt.createMany({ data: rows });
      try {
        const { a } = await supersededForm();
        // Eski formlar: iyzico hep "belirsiz" der (ör. 5087 dışı hata kodu) → izleme hiç bitmez.
        vi.spyOn(iyzico, "retrieveCheckoutForm").mockImplementation(async (expected, token) =>
          token.startsWith("stale-") ? notFilled : paidOutcome(expected.attemptId));
        vi.spyOn(iyzico, "inquire").mockResolvedValue({ result: "UNCERTAIN", iyzicoPaymentId: null, message: "test: 10051" });

        for (let round = 0; round < 3; round++) {
          await reconciler.runOnce();
        }

        // Beklenen: ödenmiş form birkaç turda yakalanır. Gerçekleşen: hiç sorulmaz.
        expect((await store.get(a.attemptId)).status).toBe("SUCCEEDED");
      } finally {
        await db.paymentAttempt.updateMany({ where: { id: { in: staleIds } }, data: { formWatchUntil: null } });
      }
    });
  });

  // ------------------------------------------------------------------ 7. kuyruk yolu: canlı form sorulamazsa

  describe("kuyruktan gelen 2D isteği ve canlı form", () => {
    const command = (orderId: number, overrides: Partial<ChargeRequested> = {}): ChargeRequested => ({
      type: "ChargeRequested",
      version: 1,
      attemptId: randomUUID(),
      idempotencyKey: newKey(),
      deadline: new Date(Date.now() + 50_000).toISOString(),
      request: paymentBody(orderId, 40),
      ...overrides,
    });

    it("form sorgusu zaman aşımına uğrarsa mesaj tekrar denenir; süre dolunca tek PaymentFailed ile kuyruktan çıkar, form dokunulmaz", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const form = await startForm(orderId, 40);
      vi.spyOn(iyzico, "retrieveCheckoutForm").mockRejectedValue(new ProviderNoAnswerError("test: zaman aşımı"));
      const message = command(orderId);

      // Süre dolmadan gelen her teslim hata verir (nack → tekrar), hiçbir şey yazılmaz.
      await expect(consumer.process(message)).rejects.toThrow("doğrulanamadı");
      await expect(consumer.process(message)).rejects.toThrow("doğrulanamadı");
      expect(await db.paymentAttempt.findUnique({ where: { id: message.attemptId } })).toBeNull();

      // Süre dolduktan sonraki teslim: FAILED + PaymentFailed, hata fırlamaz (ack → kuyruktan çıkar).
      const expired = { ...message, deadline: new Date(Date.now() - 1_000).toISOString() };
      await expect(consumer.process(expired)).resolves.toBeUndefined();
      await expect(consumer.process(expired)).resolves.toBeUndefined();

      const rejected = await store.get(message.attemptId);
      expect(rejected.status).toBe("FAILED");
      expect(await eventTypes(message.attemptId)).toEqual(["PaymentFailed"]);
      expect((await store.get(form.attemptId)).status).toBe("AWAITING_3DS");
      expect(iyzico.charges).toBe(0);
    });

    it("izlenen form ödenmişse kuyruk isteği çekim yapmaz: form SUCCEEDED, istek PaymentFailed", async () => {
      const { orderId, a, b } = await supersededForm();
      // B de iptal edilmiş olsun: siparişte aktif deneme yok, yalnız izlenen A var.
      await store.move(b.attemptId, "AWAITING_3DS", { to: "FAILED", note: "test", failureReason: "test" });
      await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = NULL WHERE id = ${b.attemptId}::uuid`;
      iyzico.checkoutFormResult = "PAID";
      const message = command(orderId);

      await consumer.process(message);

      expect(iyzico.charges).toBe(0);
      expect((await store.get(a.attemptId)).status).toBe("SUCCEEDED");
      expect(await eventTypes(message.attemptId)).toEqual(["PaymentFailed"]);
    });
  });

  // ------------------------------------------------------------------ 4. migration backfill

  describe("migration 20261119000000_form_watch", () => {
    it("backfill yalnız son 35 dk'da FAILED olmuş token'lı satırları izlemeye alır; bitiş = created_at + 35 dk", async () => {
      const sql = readFileSync(new URL("../prisma/migrations/20261119000000_form_watch/migration.sql", import.meta.url), "utf8");
      const update = /UPDATE[\s\S]+?;/.exec(sql)?.[0];
      expect(update).toBeDefined();
      const minutesAgo = (m: number) => new Date(Date.now() - m * 60_000);
      const row = (status: "FAILED" | "AWAITING_3DS" | "SUCCEEDED", token: boolean, created: number, updated: number) => {
        const id = randomUUID();
        return {
          id, orderId: BigInt(newOrderId()), idempotencyKey: newKey(), requestHash: "m".repeat(64), amount: "10.00",
          currency: "TRY", threeDS: true, status, checkoutToken: token ? `mig-${id}` : null, traceId: TRACE,
          createdAt: minutesAgo(created), updatedAt: minutesAgo(updated),
        };
      };
      const recent = row("FAILED", true, 20, 10);
      const old = row("FAILED", true, 60, 40);
      const noToken = row("FAILED", false, 20, 5);
      const awaiting = row("AWAITING_3DS", true, 20, 5);
      const succeeded = row("SUCCEEDED", true, 20, 5);
      const expiredButRecent = row("FAILED", true, 50, 5);
      const all = [recent, old, noToken, awaiting, succeeded, expiredButRecent];

      class Rollback extends Error {}
      let after: Map<string, Date | null> = new Map();
      await db.$transaction(async (tx) => {
        await tx.paymentAttempt.createMany({ data: all });
        await tx.$executeRawUnsafe(update!);
        const rows = await tx.paymentAttempt.findMany({ where: { id: { in: all.map((r) => r.id) } } });
        after = new Map(rows.map((r) => [r.id, r.formWatchUntil]));
        throw new Rollback(); // paylaşılan test veritabanındaki diğer satırlar etkilenmesin
      }).catch((error: unknown) => {
        if (!(error instanceof Rollback)) {
          throw error;
        }
      });

      expect(after.get(recent.id)?.getTime()).toBe(recent.createdAt.getTime() + 35 * 60_000);
      expect(after.get(old.id)).toBeNull();
      expect(after.get(noToken.id)).toBeNull();
      expect(after.get(awaiting.id)).toBeNull();
      expect(after.get(succeeded.id)).toBeNull();
      // Ömrü çoktan dolmuş ama yakın zamanda FAILED olmuş form: bitiş geçmişte → ilk turda inquire ile kesinleşir.
      expect(after.get(expiredButRecent.id)!.getTime()).toBeLessThan(Date.now());
    });
  });
});
