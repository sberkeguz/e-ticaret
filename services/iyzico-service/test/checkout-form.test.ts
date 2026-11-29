import type { INestApplication } from "@nestjs/common";
import request from "supertest";
import { afterAll, beforeAll, beforeEach, describe, expect, it } from "vitest";
import { AttemptStore, FormNotVerifiedError } from "../src/attempt/attempt.store.js";
import type { PaymentEvent } from "../src/events/payment-events.js";
import { Reconciler } from "../src/payment/reconciler.js";
import { PrismaService } from "../src/prisma.service.js";
import type { FakeIyzicoGateway } from "./fake-iyzico.gateway.js";
import { createTestApp, newKey, newOrderId, paymentBody, TOKEN } from "./test-app.js";

/**
 * iyzico Ödeme Formu: kart bilgisi bize hiç gelmez. Müşteri iyzico'nun formunu doldurur, iyzico
 * dönüşte yalnızca token gönderir; sonuç iyzico'ya sorulur.
 */
describe("iyzico Ödeme Formu (kartsız akış)", () => {
  let app: INestApplication;
  let iyzico: FakeIyzicoGateway;
  let store: AttemptStore;
  let db: PrismaService;
  let reconciler: Reconciler;

  beforeAll(async () => {
    ({ app, iyzico } = await createTestApp());
    store = app.get(AttemptStore);
    db = app.get(PrismaService);
    reconciler = app.get(Reconciler);
  });
  afterAll(async () => {
    // Bu dosyanın izlenen formları sonraki test dosyalarının mutabakat turlarına karışmasın.
    await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = NULL WHERE form_watch_until IS NOT NULL`;
    await app.close();
  });
  beforeEach(() => iyzico.reset());

  const post = (path: string) => request(app.getHttpServer()).post(path).set("X-Internal-Token", TOKEN);

  /** Kartsız form isteği; "Prefer: respond-async" gönderilse bile form içeriği hemen döner. */
  async function startForm(amount = 30, orderId = newOrderId()) {
    const { card: _card, ...body } = paymentBody(orderId, amount);
    const response = await post("/payments").set("Idempotency-Key", newKey()).set("Prefer", "respond-async")
      .send({ ...body, mode: "checkout-form" });
    return response;
  }

  it("kart bilgisi olmadan başlar; form içeriği döner, deneme müşteriyi bekler", async () => {
    const response = await startForm();

    expect(response.status).toBe(201);
    expect(response.body.status).toBe("AWAITING_3DS");
    expect(response.body.checkoutFormContent).toContain("iyzipay-checkout-form");
    expect(iyzico.checkoutFormStarts).toBe(1);
    expect(iyzico.charges).toBe(0);
    const stored = await store.get(response.body.attemptId);
    expect(stored.checkoutToken).toBe(`cf-${response.body.attemptId}`);
  });

  it("kartla ödeme seçilip kart gönderilmezse 400", async () => {
    const { card: _card, ...body } = paymentBody(newOrderId(), 10);
    const response = await post("/payments").set("Idempotency-Key", newKey()).send(body);
    expect(response.status).toBe(400);
  });

  it("yanlış token'la gelen dönüş reddedilir, para durumu değişmez", async () => {
    const { body: started } = await startForm();

    const response = await post(`/payments/${started.attemptId}/checkout-form-complete`).send({ token: "baska-token" });

    expect(response.status).toBe(400);
    expect((await store.get(started.attemptId)).status).toBe("AWAITING_3DS");
    expect(iyzico.checkoutFormRetrieves).toBe(0);
  });

  it("doğru token'la aynı uzunlukta ama farklı token reddedilir (sabit sürede karşılaştırma)", async () => {
    const { body: started } = await startForm();
    const real = `cf-${started.attemptId}`;
    const forged = real.slice(0, -1) + (real.endsWith("0") ? "1" : "0");

    const response = await post(`/payments/${started.attemptId}/checkout-form-complete`).send({ token: forged });

    expect(response.status).toBe(400);
    expect((await store.get(started.attemptId)).status).toBe("AWAITING_3DS");
    expect(iyzico.checkoutFormRetrieves).toBe(0);
  });

  it("doğru dönüşte sonuç iyzico'ya sorulur: ödeme alınır, olay yazılır; ikinci dönüş bir şey yapmaz", async () => {
    const { body: started } = await startForm(45);
    const token = `cf-${started.attemptId}`;

    const first = await post(`/payments/${started.attemptId}/checkout-form-complete`).send({ token });
    const second = await post(`/payments/${started.attemptId}/checkout-form-complete`).send({ token });

    expect(first.body.status).toBe("SUCCEEDED");
    expect(first.body.iyzicoPaymentId).toBe(`cf-pay-${started.attemptId}`);
    expect(second.body.status).toBe("SUCCEEDED");
    expect(iyzico.checkoutFormRetrieves).toBe(1);
    expect(await eventTypes(started.attemptId)).toEqual(["PaymentSucceeded"]);
  });

  it("kart reddedildiyse deneme başarısız olur", async () => {
    iyzico.checkoutFormResult = "DECLINED";
    const { body: started } = await startForm();

    const response = await post(`/payments/${started.attemptId}/checkout-form-complete`).send({ token: `cf-${started.attemptId}` });

    expect(response.body.status).toBe("FAILED");
    expect(response.body.failureReason).toBe("Kart reddedildi");
  });

  it("dönüşü bize hiç ulaşmayan ama ödenmiş form, mutabakatta yakalanır", async () => {
    const { body: started } = await startForm();
    await age(started.attemptId, 20);

    await reconciler.runOnce();

    expect((await store.get(started.attemptId)).status).toBe("SUCCEEDED");
    expect(await eventTypes(started.attemptId)).toEqual(["PaymentSucceeded"]);
  });

  it("açık bırakılan form, süresi dolana kadar beklenir; dolunca iyzico'da kaydı yoksa kapanır", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN"; // müşteri formu doldurmadı
    iyzico.inquiryResult = "NOT_FOUND";
    const { body: started } = await startForm();

    await age(started.attemptId, 20);
    await reconciler.runOnce();
    expect((await store.get(started.attemptId)).status).toBe("AWAITING_3DS");
    expect(iyzico.inquiries).toBe(0);

    await age(started.attemptId, 40);
    await reconciler.runOnce();
    expect((await store.get(started.attemptId)).status).toBe("FAILED");
    expect(iyzico.inquiries).toBe(1);
    expect(iyzico.charges).toBe(0);
  });

  // ------------------------------------------------ Y5: belirsiz form sonucu FAILED yapılmaz

  it("paymentId'li belirsiz form sonucu (ör. fraud incelemesi) beklemeden VERIFYING olur, ödeme numarası yazılır", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    iyzico.uncertainFormHasPaymentId = true;
    const { body: started } = await startForm();
    await age(started.attemptId, 20);

    await reconciler.runOnce();

    const attempt = await store.get(started.attemptId);
    expect(attempt.status).toBe("VERIFYING");
    expect(attempt.iyzicoPaymentId).toBe(`cf-pay-${started.attemptId}`);
    expect(await eventTypes(started.attemptId)).toEqual(["PaymentVerifying"]);
  });

  it("paymentId'li belirsiz form sonucu, form ömrü dolmuş olsa da FAILED değil VERIFYING olur", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    iyzico.uncertainFormHasPaymentId = true;
    const { body: started } = await startForm();
    await age(started.attemptId, 40);

    await reconciler.runOnce();

    const attempt = await store.get(started.attemptId);
    expect(attempt.status).toBe("VERIFYING");
    expect(attempt.iyzicoPaymentId).toBe(`cf-pay-${started.attemptId}`);
  });

  it("ömrü dolmuş, paymentId'siz belirsiz form iyzico'ya conversationId ile sorulur; ödenmişse SUCCEEDED olur", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    iyzico.inquiryResult = "PAID";
    const { body: started } = await startForm();
    await age(started.attemptId, 40);

    await reconciler.runOnce();

    const attempt = await store.get(started.attemptId);
    expect(attempt.status).toBe("SUCCEEDED");
    expect(attempt.iyzicoPaymentId).toBe(`pay-${started.attemptId}`);
    expect(await eventTypes(started.attemptId)).toEqual(["PaymentSucceeded"]);
  });

  it("ömrü dolmuş form için iyzico sorgusu yapılamazsa deneme AWAITING_3DS kalır (sonraki tur)", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    iyzico.inquiryUnreachable = true;
    const { body: started } = await startForm();
    await age(started.attemptId, 40);

    await reconciler.runOnce();

    expect((await store.get(started.attemptId)).status).toBe("AWAITING_3DS");
    expect(await eventTypes(started.attemptId)).toEqual([]);
  });

  it("mutabakatta reddedilen form FAILED olur ve iyzico ödeme numarası yazılır", async () => {
    iyzico.checkoutFormResult = "DECLINED";
    const { body: started } = await startForm();
    await age(started.attemptId, 20);

    await reconciler.runOnce();

    const attempt = await store.get(started.attemptId);
    expect(attempt.status).toBe("FAILED");
    expect(attempt.iyzicoPaymentId).toBe(`cf-pay-${started.attemptId}`);
    expect(await eventTypes(started.attemptId)).toEqual(["PaymentFailed"]);
  });

  // ------------------------------------------------ Y4: yeni deneme, ödenmiş olabilecek formu sormadan iptal etmez

  it("ödenmiş form varken yeni form istenirse 409; eski form SUCCEEDED olur, ek çekim yok", async () => {
    const orderId = newOrderId();
    const { body: a } = await startForm(30, orderId);

    const second = await startForm(30, orderId);

    expect(second.status).toBe(409);
    expect((await store.get(a.attemptId)).status).toBe("SUCCEEDED");
    expect(await eventTypes(a.attemptId)).toEqual(["PaymentSucceeded"]);
    expect(iyzico.checkoutFormStarts).toBe(1);
    expect(iyzico.charges).toBe(0);
  });

  it("eski formun durumu iyzico'dan öğrenilemezse 502; eski form dokunulmadan kalır", async () => {
    const orderId = newOrderId();
    const { body: a } = await startForm(30, orderId);
    iyzico.checkoutFormUnreachable = true;

    const second = await startForm(30, orderId);

    expect(second.status).toBe(502);
    expect(second.body.detail).toContain("doğrulanamadı");
    const attempt = await store.get(a.attemptId);
    expect(attempt.status).toBe("AWAITING_3DS");
    expect(attempt.formWatchUntil).toBeNull();
    expect(await eventTypes(a.attemptId)).toEqual([]);
    expect(iyzico.checkoutFormStarts).toBe(1);
  });

  it("doldurulmamış form yeni formla değiştirilir ama izlenir; sonradan ödenirse mutabakat SUCCEEDED yapar", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    const orderId = newOrderId();
    const { body: a } = await startForm(30, orderId);

    const second = await startForm(30, orderId);

    expect(second.status).toBe(201);
    expect(second.body.status).toBe("AWAITING_3DS");
    const superseded = await store.get(a.attemptId);
    expect(superseded.status).toBe("FAILED");
    expect(superseded.formWatchUntil).not.toBeNull();

    iyzico.checkoutFormResult = "PAID"; // müşteri eski sekmedeki formu ödedi
    await reconciler.runOnce();

    const paid = await store.get(a.attemptId);
    expect(paid.status).toBe("SUCCEEDED");
    expect(paid.formWatchUntil).toBeNull();
    expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
    expect(iyzico.charges).toBe(0);
  });

  it("yeni form ödendikten sonra eski form da ödenirse eski deneme VERIFYING olur (admin incelemesi)", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    const orderId = newOrderId();
    const { body: a } = await startForm(30, orderId);
    const { body: b } = await startForm(30, orderId);
    iyzico.checkoutFormResult = "PAID";
    const completed = await post(`/payments/${b.attemptId}/checkout-form-complete`).send({ token: `cf-${b.attemptId}` });
    expect(completed.body.status).toBe("SUCCEEDED");

    await reconciler.runOnce();

    const late = await store.get(a.attemptId);
    expect(late.status).toBe("VERIFYING");
    expect(late.iyzicoPaymentId).toBe(`cf-pay-${a.attemptId}`);
    expect(late.failureReason).toContain("ikinci başarılı ödeme");
    expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentVerifying"]);
  });

  it("izlenen formun dönüşü geç gelirse hemen sorulur ve ödenmişse SUCCEEDED olur", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    const orderId = newOrderId();
    const { body: a } = await startForm(30, orderId);
    await startForm(30, orderId);
    iyzico.checkoutFormResult = "PAID";

    const response = await post(`/payments/${a.attemptId}/checkout-form-complete`).send({ token: `cf-${a.attemptId}` });

    expect(response.body.status).toBe("SUCCEEDED");
    expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed", "PaymentSucceeded"]);
  });

  it("izleme süresi dolan form iyzico'da kayıtsızsa izleme biter; ikinci PaymentFailed yayınlanmaz", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    iyzico.inquiryResult = "NOT_FOUND";
    const orderId = newOrderId();
    const { body: a } = await startForm(30, orderId);
    await startForm(30, orderId);
    await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET form_watch_until = now() - interval '1 minute' WHERE id = ${a.attemptId}::uuid`;

    await reconciler.runOnce();

    const ended = await store.get(a.attemptId);
    expect(ended.status).toBe("FAILED");
    expect(ended.formWatchUntil).toBeNull();
    expect(await eventTypes(a.attemptId)).toEqual(["PaymentFailed"]);
  });

  it("kartlı 3D'nin bırakılan SMS ekranı yeni denemede iyzico'ya sorulmadan iptal edilir", async () => {
    const orderId = newOrderId();
    const first = await post("/payments").set("Idempotency-Key", newKey()).send(paymentBody(orderId, 20, true));
    expect(first.body.status).toBe("AWAITING_3DS");

    const second = await post("/payments").set("Idempotency-Key", newKey()).send(paymentBody(orderId, 20));

    expect(second.status).toBe(201);
    expect(second.body.status).toBe("SUCCEEDED");
    expect((await store.get(first.body.attemptId)).status).toBe("FAILED");
    expect(iyzico.checkoutFormRetrieves).toBe(0);
  });

  it("veritabanı katmanı: sorulmamış canlı form varken yeni deneme açılmaz, form dokunulmadan kalır", async () => {
    iyzico.checkoutFormResult = "UNCERTAIN";
    const orderId = newOrderId();
    const { body: a } = await startForm(30, orderId);

    await expect(store.create({
      orderId, idempotencyKey: newKey(), requestHash: "r".repeat(64), amount: "30.00", threeDS: false, traceId: "d".repeat(32),
    })).rejects.toBeInstanceOf(FormNotVerifiedError);
    expect((await store.get(a.attemptId)).status).toBe("AWAITING_3DS");
  });

  async function age(id: string, minutesAgo: number): Promise<void> {
    await db.$executeRaw`UPDATE "iyzico"."payment_attempts" SET created_at = now() - make_interval(mins => ${minutesAgo}),
        updated_at = now() - make_interval(mins => ${minutesAgo}) WHERE id = ${id}::uuid`;
  }

  async function eventTypes(id: string): Promise<string[]> {
    const rows = await db.outboxMessage.findMany({ orderBy: { createdAt: "asc" } });
    return rows.filter((row) => (row.payload as unknown as PaymentEvent).data.attemptId === id).map((row) => row.type);
  }
});
