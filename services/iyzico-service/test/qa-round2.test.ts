import type { INestApplication } from "@nestjs/common";
import { plainToInstance } from "class-transformer";
import { validate } from "class-validator";
import { randomUUID } from "node:crypto";
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { CheckoutFormCallback, CreatePaymentRequest, type PaymentAttemptView, type ThreeDSCallback } from "../src/api/payment.dto.js";
import { AttemptStore } from "../src/attempt/attempt.store.js";
import { type ChargeRequested, ChargeRequestsConsumer } from "../src/events/charge-requests.consumer.js";
import type { PaymentEvent } from "../src/events/payment-events.js";
import { PaymentAttemptService } from "../src/payment/payment-attempt.service.js";
import { Reconciler } from "../src/payment/reconciler.js";
import { PrismaService } from "../src/prisma.service.js";
import { type ChargeOutcome, ProviderNoAnswerError } from "../src/provider/iyzico.gateway.js";
import type { FakeIyzicoGateway } from "./fake-iyzico.gateway.js";
import { createTestApp, newKey, newOrderId, paymentBody, paymentRequest } from "./test-app.js";

const TRACE = "b".repeat(32);

/**
 * QA 2. tur: geç ödenen form ile confirm / kuyruk 2D yarışı, form-callback token sınırı,
 * form_watch_checked_at dönüşümü.
 */
describe("QA 2. tur", () => {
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
    await clearAllWatches();
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });

  async function clearAllWatches(): Promise<void> {
    await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = NULL WHERE form_watch_until IS NOT NULL`;
  }

  async function startForm(orderId: number, amount = 30): Promise<PaymentAttemptView> {
    const { card: _card, ...body } = paymentBody(orderId, amount);
    const request = plainToInstance(CreatePaymentRequest, { ...body, mode: "checkout-form" });
    return (await payments.start(newKey(), TRACE, request)).view;
  }

  async function eventTypes(attemptId: string): Promise<string[]> {
    const rows = await db.outboxMessage.findMany({ orderBy: { createdAt: "asc" } });
    return rows
      .map((row) => row.payload as unknown as PaymentEvent)
      .filter((payload) => payload.data.attemptId === attemptId)
      .map((event) => event.type);
  }

  async function cardEvents(attemptId: string): Promise<PaymentEvent[]> {
    const rows = await db.outboxMessage.findMany({ orderBy: { createdAt: "asc" } });
    return rows
      .map((row) => row.payload as unknown as PaymentEvent)
      .filter((payload) => payload.data.attemptId === attemptId);
  }

  async function settled<T>(work: Promise<T>): Promise<T | Error> {
    return work.catch((error: unknown) => error as Error);
  }

  function threeDSOk(view: PaymentAttemptView): ThreeDSCallback {
    return {
      status: "success", paymentId: view.iyzicoPaymentId ?? undefined, conversationData: "data",
      conversationId: view.attemptId, mdStatus: "1", signature: "imza",
    };
  }

  const notFilled: ChargeOutcome = { result: "UNCERTAIN", iyzicoPaymentId: null, message: "test: form doldurulmadı" };

  /** Para çekilmiş her denemenin son durumu SUCCEEDED/VERIFYING olmalı ve olayı yayınlanmış olmalı. */
  async function expectChargedIsVisible(attemptId: string): Promise<void> {
    const attempt = await store.get(attemptId);
    expect(["SUCCEEDED", "VERIFYING"]).toContain(attempt.status);
    const types = await eventTypes(attemptId);
    expect(types.some((t) => t === "PaymentSucceeded" || t === "PaymentVerifying")).toBe(true);
  }

  // ------------------------------------------------------------------ 1. token sınırı

  describe("form-callback token sınırı", () => {
    it("iyzico-service 100 karakterden uzun token'ı DTO'da reddeder (backend 256'ya kadar iletiyor)", async () => {
      const ok = plainToInstance(CheckoutFormCallback, { token: "a".repeat(100) });
      const tooLong = plainToInstance(CheckoutFormCallback, { token: "a".repeat(101) });
      expect(await validate(ok)).toHaveLength(0);
      expect(await validate(tooLong)).not.toHaveLength(0);
    });

    it("gerçek biçimli (UUID) iyzico form token'ı 100 sınırının çok altında: 36 karakter", () => {
      // iyzico checkoutform/initialize token'ı UUID biçimindedir (ör. 2f4e0a3c-...); sahte gateway "cf-<uuid>" (39).
      expect(randomUUID().length).toBe(36);
      expect(/^[A-Za-z0-9._-]{1,256}$/.test(`cf-${randomUUID()}`)).toBe(true);
    });
  });

  // ------------------------------------------------------------------ 5. confirm ↔ geç ödenen form

  describe("moveUnlessOrderPaid ↔ settleLateForm yarışı", () => {
    it("aynı anda: SMS onayı (confirm) ve eski formun ödenmiş dönüşü — para çeken her deneme görünür, iki SUCCEEDED yok", async () => {
      const outcomes = new Set<string>();
      for (let round = 0; round < 6; round++) {
        iyzico.reset();
        iyzico.checkoutFormResult = "UNCERTAIN";
        const orderId = newOrderId();
        const form = await startForm(orderId, 30);
        const card3d = (await payments.start(newKey(), TRACE, paymentRequest(orderId, 30, true))).view;
        expect(card3d.status).toBe("AWAITING_3DS");

        iyzico.checkoutFormResult = "PAID";
        iyzico.delayMs = 50 + round * 30;
        // Çift turlarda SMS onayı formun iyzico cevabından sonra gelir (form önce kilidi alır).
        const stagger = round % 2 === 0 ? iyzico.delayMs + 100 : 0;
        const [formResult, threeDSResult] = await Promise.all([
          settled(payments.completeCheckoutForm(form.attemptId, { token: `cf-${form.attemptId}` })),
          new Promise((resolve) => setTimeout(resolve, stagger))
            .then(() => settled(payments.completeThreeDS(card3d.attemptId, threeDSOk(card3d)))),
        ]);
        expect(formResult).not.toBeInstanceOf(Error);
        expect(threeDSResult).not.toBeInstanceOf(Error);

        const rows = await db.paymentAttempt.findMany({ where: { orderId: BigInt(orderId) } });
        expect(rows.filter((r) => r.status === "SUCCEEDED")).toHaveLength(1);
        // Form müşteriden para çekti (iyzico PAID dedi).
        await expectChargedIsVisible(form.attemptId);
        outcomes.add(`confirm=${iyzico.threeDSCompletions} form=${rows.find((r) => r.id === form.attemptId)?.status}`);
        if (iyzico.threeDSCompletions > 0) {
          // confirm gitti: kart da çekildi → görünür olmalı (VERIFYING + PaymentVerifying ya da SUCCEEDED).
          await expectChargedIsVisible(card3d.attemptId);
        } else {
          expect((await store.get(card3d.attemptId)).status).toBe("FAILED");
        }
      }
      // İki sıra da gerçekten yaşandı: form önce (confirm gitmez) ve confirm önce (ikinci çekim görünür).
      expect([...outcomes]).toContain("confirm=0 form=SUCCEEDED");
      expect([...outcomes].some((o) => o.startsWith("confirm=1"))).toBe(true);
    });

    /**
     * KANIT (backend PaymentEventHandlerPermutationQaTest.reviewAttemptDisplacedByLateFormSuccessIsNotSilentlyDropped için):
     * Kartlı 3D'nin confirm cevabı kaybolur → VERIFYING (PaymentVerifying yayınlanır, backend REVIEW).
     * Sonra müşteri eski formu öder → form SUCCEEDED (PaymentSucceeded). iyzico kartın parasının da çekildiğini
     * söyleyince kart denemesi tek-başarı indeksi yüzünden VERIFYING'de kalır, ama artık sessiz kalmaz:
     * "ikinci başarılı ödeme" sebebiyle ikinci bir PaymentVerifying yayınlanır (önceden yeni olay yoktu).
     */
    it("KANIT: REVIEW'daki kart denemesi, geç ödenen form SUCCEEDED olduktan sonra kesinleşince ikinci başarılı ödeme olarak yeniden PaymentVerifying yayınlar", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const form = await startForm(orderId, 30);
      const card3d = (await payments.start(newKey(), TRACE, paymentRequest(orderId, 30, true))).view;

      vi.spyOn(iyzico, "completeThreeDS").mockRejectedValue(new ProviderNoAnswerError("test: cevap düştü"));
      iyzico.inquiryResult = "UNCERTAIN";
      expect((await payments.completeThreeDS(card3d.attemptId, threeDSOk(card3d))).status).toBe("VERIFYING");

      iyzico.checkoutFormResult = "PAID";
      expect((await payments.completeCheckoutForm(form.attemptId, { token: `cf-${form.attemptId}` })).status).toBe("SUCCEEDED");

      iyzico.inquiryResult = "PAID"; // iyzico: kartın parası da çekilmiş
      expect((await payments.verify(card3d.attemptId)).status).toBe("VERIFYING");

      expect(await eventTypes(card3d.attemptId)).toEqual(["PaymentVerifying", "PaymentVerifying"]);
      expect(await eventTypes(form.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
    });

    /**
     * Düzeltme: VERIFYING'deki deneme için iyzico kesin "para çekildi" der ama sipariş başka bir ödemeyle
     * (geç ödenen form) zaten SUCCEEDED ise deneme sessiz kalmaz: ödeme numarası yazılır ve "ikinci başarılı
     * ödeme" sebebiyle yeni sıra numaralı PaymentVerifying yayınlanır. Sonraki turlarda tekrar yayınlanmaz.
     */
    it("VERIFYING denemesi, sipariş başka ödemeyle SUCCEEDED iken iyzico 'çekildi' deyince ödeme numarasıyla bir kez yeniden PaymentVerifying yayınlar", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const form = await startForm(orderId, 30);

      // 2D çekimin cevabı kaybolur: deneme VERIFYING, ödeme numarası henüz bilinmiyor.
      vi.spyOn(iyzico, "charge").mockRejectedValue(new ProviderNoAnswerError("test: cevap düştü"));
      iyzico.inquiryResult = "UNCERTAIN";
      const card = (await payments.start(newKey(), TRACE, paymentRequest(orderId, 30))).view;
      expect(card.status).toBe("VERIFYING");
      expect(card.iyzicoPaymentId).toBeNull();

      iyzico.checkoutFormResult = "PAID";
      expect((await payments.completeCheckoutForm(form.attemptId, { token: `cf-${form.attemptId}` })).status).toBe("SUCCEEDED");

      iyzico.inquiryResult = "PAID"; // iyzico: 2D'nin parası da çekilmiş
      const after = await payments.verify(card.attemptId);
      expect(after.status).toBe("VERIFYING");
      expect(after.iyzicoPaymentId).toBe(`pay-${card.attemptId}`);
      expect(after.failureReason).toBe("Aynı sipariş için ikinci başarılı ödeme; admin incelemeli.");

      const events = await cardEvents(card.attemptId);
      expect(events.map((e) => e.type)).toEqual(["PaymentVerifying", "PaymentVerifying"]);
      expect(events[1].sequence).toBeGreaterThan(events[0].sequence);
      expect(events[1].data.iyzicoPaymentId).toBe(`pay-${card.attemptId}`);
      expect(events[1].data.failureReason).toBe("Aynı sipariş için ikinci başarılı ödeme; admin incelemeli.");

      // Aynı cevap sonraki doğrulamalarda ve mutabakat turlarında yeni olay doğurmaz.
      await payments.verify(card.attemptId);
      await reconciler.runOnce(new Date(Date.now() + 5 * 60_000));
      await reconciler.runOnce(new Date(Date.now() + 6 * 60_000));
      expect((await cardEvents(card.attemptId)).map((e) => e.type)).toEqual(["PaymentVerifying", "PaymentVerifying"]);
      expect((await store.get(card.attemptId)).status).toBe("VERIFYING");
      expect(await eventTypes(form.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
    });

    it("geç ödenen form ikinci başarılı ödeme olarak VERIFYING olduktan sonra mutabakat turları yeni olay yayınlamaz", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const form = await startForm(orderId, 30);
      const card = (await payments.start(newKey(), TRACE, paymentRequest(orderId, 30))).view;
      expect(card.status).toBe("SUCCEEDED");

      iyzico.checkoutFormResult = "PAID";
      iyzico.inquiryResult = "PAID";
      expect((await payments.completeCheckoutForm(form.attemptId, { token: `cf-${form.attemptId}` })).status).toBe("VERIFYING");
      await payments.verify(form.attemptId);
      await reconciler.runOnce(new Date(Date.now() + 5 * 60_000));
      expect(await eventTypes(form.attemptId)).toEqual(["PaymentFailed", "PaymentVerifying"]);
      expect((await store.get(form.attemptId)).status).toBe("VERIFYING");
    });

    /**
     * KANIT (Direktör kararıyla düzeltildi; önceden C FAILED kalıyor ve yeni olay yayınlanmıyordu):
     * siparişte SUCCEEDED (A) ve "ikinci başarılı ödeme" VERIFYING'i (B) varken üçüncü bir eski form (C)
     * geç ödenirse C ne SUCCEEDED (tek-başarı indeksi) ne VERIFYING (tek-aktif indeksi) olabilir. C FAILED
     * kalır ama ödeme numarası yazılır ve PaymentExtraCharged ("para çekildi, siparişe sayılamadı") yayınlanır.
     */
    it("KANIT: üçüncü geç ödenen form, siparişte SUCCEEDED + VERIFYING varken FAILED kalır ve PaymentExtraCharged yayınlar", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const b = await startForm(orderId, 30);
      const c = await startForm(orderId, 30); // B izlenir
      const a = (await payments.start(newKey(), TRACE, paymentRequest(orderId, 30))).view; // C izlenir
      expect(a.status).toBe("SUCCEEDED");

      iyzico.checkoutFormResult = "PAID";
      expect((await payments.completeCheckoutForm(b.attemptId, { token: `cf-${b.attemptId}` })).status).toBe("VERIFYING");
      expect((await payments.completeCheckoutForm(c.attemptId, { token: `cf-${c.attemptId}` })).status).toBe("FAILED");

      expect(await eventTypes(c.attemptId)).toEqual(["PaymentFailed", "PaymentExtraCharged"]);
      expect((await store.get(c.attemptId)).formWatchUntil).not.toBeNull();
    });

    it("PaymentExtraCharged sözleşmesi: ayrı routing key, EXTRA_CHARGED durumu, ödeme numarası, yeni sıra; aynı cevap tekrar yayınlanmaz", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const b = await startForm(orderId, 30);
      const c = await startForm(orderId, 30);
      await payments.start(newKey(), TRACE, paymentRequest(orderId, 30));
      iyzico.checkoutFormResult = "PAID";
      await payments.completeCheckoutForm(b.attemptId, { token: `cf-${b.attemptId}` });
      await payments.completeCheckoutForm(c.attemptId, { token: `cf-${c.attemptId}` });

      const row = (await db.outboxMessage.findMany({ where: { type: "PaymentExtraCharged" } }))
        .find((r) => (r.payload as unknown as PaymentEvent).data.attemptId === c.attemptId)!;
      expect(row.exchange).toBe("payments");
      expect(row.routingKey).toBe("payment.extra_charged");
      const event = row.payload as unknown as PaymentEvent;
      const [failed] = await cardEvents(c.attemptId);
      expect(event).toMatchObject({
        type: "PaymentExtraCharged", version: 1, traceId: TRACE,
        data: {
          attemptId: c.attemptId, orderId, status: "EXTRA_CHARGED", amount: "30.00", currency: "TRY",
          iyzicoPaymentId: `cf-pay-${c.attemptId}`,
        },
      });
      expect(event.data.failureReason).toContain("para çekildi");
      expect(event.data.failureReason).toContain("admin incelemeli");
      expect(event.sequence).toBeGreaterThan(failed.sequence);
      const stored = await store.get(c.attemptId);
      expect(stored.status).toBe("FAILED");
      expect(stored.iyzicoPaymentId).toBe(`cf-pay-${c.attemptId}`);
      expect((await store.events(c.attemptId)).at(-1)).toMatchObject({ fromStatus: "FAILED", toStatus: "FAILED" });

      // Aynı form dönüşü ve mutabakat turları aynı ödeme için yeni olay doğurmaz.
      await payments.completeCheckoutForm(c.attemptId, { token: `cf-${c.attemptId}` });
      await reconciler.runOnce(new Date(Date.now() + 5 * 60_000));
      await reconciler.runOnce(new Date(Date.now() + 6 * 60_000));
      expect(await eventTypes(c.attemptId)).toEqual(["PaymentFailed", "PaymentExtraCharged"]);
    });

    it("paymentId'li belirsiz form, aktif deneme yüzünden VERIFYING yapılamazsa 'çekilmiş olabilir' ile bir kez PaymentExtraCharged yayınlar; engel kalkınca VERIFYING olur", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const form = await startForm(orderId, 30);
      vi.spyOn(iyzico, "charge").mockRejectedValue(new ProviderNoAnswerError("test: cevap düştü"));
      iyzico.inquiryResult = "UNCERTAIN";
      const card = (await payments.start(newKey(), TRACE, paymentRequest(orderId, 30))).view;
      expect(card.status).toBe("VERIFYING"); // siparişin aktif denemesi

      iyzico.uncertainFormHasPaymentId = true;
      const formAttempt = await store.get(form.attemptId);
      expect((await payments.watchSupersededForm(formAttempt)).status).toBe("FAILED");
      expect((await payments.watchSupersededForm(await store.get(form.attemptId))).status).toBe("FAILED");
      const events = await cardEvents(form.attemptId);
      expect(events.map((e) => e.type)).toEqual(["PaymentFailed", "PaymentExtraCharged"]);
      expect(events[1].data.failureReason).toContain("çekilmiş olabilir");
      expect(events[1].data.iyzicoPaymentId).toBe(`cf-pay-${form.attemptId}`);

      // Engel kalkar (kart reddedildi): form izlemede kaldığı için normal yoldan VERIFYING olur.
      iyzico.inquiryResult = "DECLINED";
      expect((await payments.verify(card.attemptId)).status).toBe("FAILED");
      expect((await payments.watchSupersededForm(await store.get(form.attemptId))).status).toBe("VERIFYING");
      expect(await eventTypes(form.attemptId)).toEqual(["PaymentFailed", "PaymentExtraCharged", "PaymentVerifying"]);
    });
  });

  // ------------------------------------------------------------------ 5b. kuyruk 2D ↔ geç ödenen form

  describe("kuyruktan gelen 2D ↔ geç ödenen form", () => {
    const command = (orderId: number): ChargeRequested => ({
      type: "ChargeRequested",
      version: 1,
      attemptId: randomUUID(),
      idempotencyKey: newKey(),
      deadline: new Date(Date.now() + 50_000).toISOString(),
      request: paymentBody(orderId, 30),
    });

    it("2D çekimi iyzico'dayken eski form ödenir: form SUCCEEDED, 2D VERIFYING + PaymentVerifying (para görünür kalır)", async () => {
      iyzico.checkoutFormResult = "UNCERTAIN";
      const orderId = newOrderId();
      const a = await startForm(orderId, 30);
      const b = await startForm(orderId, 30); // A izlenir
      await store.move(b.attemptId, "AWAITING_3DS", { to: "FAILED", note: "test", failureReason: "test" });
      await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = NULL WHERE id = ${b.attemptId}::uuid`;

      const message = command(orderId);
      const realCharge = iyzico.charge.bind(iyzico);
      let formCallback: PaymentAttemptView | Error | undefined;
      vi.spyOn(iyzico, "charge").mockImplementation(async (attemptId, request) => {
        // 2D isteği iyzico'dayken müşteri eski sekmedeki formu öder.
        iyzico.checkoutFormResult = "PAID";
        formCallback = await settled(payments.completeCheckoutForm(a.attemptId, { token: `cf-${a.attemptId}` }));
        return realCharge(attemptId, request);
      });

      await consumer.process(message);

      expect(formCallback).not.toBeInstanceOf(Error);
      expect((formCallback as PaymentAttemptView).status).toBe("SUCCEEDED");
      const twoD = await store.get(message.attemptId);
      expect(twoD.status).toBe("VERIFYING");
      expect(await eventTypes(message.attemptId)).toEqual(["PaymentVerifying"]);
      expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
    });
  });

  // ------------------------------------------------------------------ 6. form_watch_checked_at dönüşümü

  describe("izlenen formların dönüşümlü sorulması", () => {
    async function seedWatched(count: number): Promise<string[]> {
      const ids: string[] = [];
      const created = new Date(Date.now() - 5 * 60_000);
      const rows = Array.from({ length: count }, (_, i) => {
        const id = randomUUID();
        ids.push(id);
        return {
          id, orderId: BigInt(newOrderId()), idempotencyKey: newKey(), requestHash: "r".repeat(64), amount: "10.00",
          currency: "TRY", threeDS: true, status: "FAILED" as const, checkoutToken: `rot-${id}`,
          formWatchUntil: new Date(Date.now() + 30 * 60_000), failureReason: "Yerine yeni bir deneme başladı.",
          traceId: TRACE, createdAt: new Date(created.getTime() + i), updatedAt: created,
        };
      });
      await db.paymentAttempt.createMany({ data: rows });
      return ids;
    }

    it("120 izlenen form: 3 turda her biri en az bir kez sorulur", async () => {
      const ids = await seedWatched(120);
      try {
        const asked = new Set<string>();
        vi.spyOn(iyzico, "retrieveCheckoutForm").mockImplementation(async (expected) => {
          asked.add(expected.attemptId);
          return notFilled;
        });
        for (let round = 0; round < 3; round++) {
          await reconciler.runOnce();
        }
        expect(ids.filter((id) => !asked.has(id))).toEqual([]);
      } finally {
        await db.paymentAttempt.updateMany({ where: { id: { in: ids } }, data: { formWatchUntil: null } });
      }
    });

    it("sorgu beklenmeyen hata verse de sıra ilerler: 60 formun hepsi 2 turda sorulur", async () => {
      const ids = await seedWatched(60);
      try {
        const asked = new Set<string>();
        vi.spyOn(iyzico, "retrieveCheckoutForm").mockImplementation(async (expected) => {
          asked.add(expected.attemptId);
          throw new Error("test: beklenmeyen hata");
        });
        await reconciler.runOnce();
        expect(asked.size).toBe(50);
        await reconciler.runOnce();
        expect(ids.filter((id) => !asked.has(id))).toEqual([]);
      } finally {
        await db.paymentAttempt.updateMany({ where: { id: { in: ids } }, data: { formWatchUntil: null } });
      }
    });
  });
});
