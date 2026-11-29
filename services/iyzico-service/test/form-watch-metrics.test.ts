import type { INestApplication } from "@nestjs/common";
import { randomUUID } from "node:crypto";
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { AttemptStore } from "../src/attempt/attempt.store.js";
import { FORM_WATCH_OVERDUE_AFTER_MS, Reconciler } from "../src/payment/reconciler.js";
import { PrismaService } from "../src/prisma.service.js";
import type { FakeIyzicoGateway } from "./fake-iyzico.gateway.js";
import { createTestApp, newKey, newOrderId } from "./test-app.js";

const TRACE = "e".repeat(32);

/** Sonucu uzun süre kesinleşmeyen izlenen formlar ölçüm olarak görünür (Grafana uyarısı için). */
describe("izlenen form ölçümü", () => {
  let app: INestApplication;
  let iyzico: FakeIyzicoGateway;
  let store: AttemptStore;
  let db: PrismaService;
  let reconciler: Reconciler;
  const ids: string[] = [];

  beforeAll(async () => {
    ({ app, iyzico } = await createTestApp());
    store = app.get(AttemptStore);
    db = app.get(PrismaService);
    reconciler = app.get(Reconciler);
  });
  afterEach(() => vi.restoreAllMocks());
  afterAll(async () => {
    await db.paymentAttempt.updateMany({ where: { id: { in: ids } }, data: { formWatchUntil: null } });
    await app.close();
  });

  function watchedForm(watchEndsAgoMs: number) {
    const id = randomUUID();
    ids.push(id);
    const created = new Date(Date.now() - watchEndsAgoMs - 35 * 60_000);
    return {
      id, orderId: BigInt(newOrderId()), idempotencyKey: newKey(), requestHash: "w".repeat(64), amount: "10.00",
      currency: "TRY", threeDS: true, status: "FAILED" as const, checkoutToken: `metric-${id}`,
      formWatchUntil: new Date(Date.now() - watchEndsAgoMs), failureReason: "Yerine yeni bir deneme başladı.",
      traceId: TRACE, createdAt: created, updatedAt: created,
    };
  }

  it("izleme bitişinin üzerinden uzun süre geçmiş, hâlâ izlenen formlar sayılır", async () => {
    // iyzico hep "belirsiz" der: izleme bitmez, durum değişmez.
    vi.spyOn(iyzico, "retrieveCheckoutForm").mockResolvedValue({ result: "UNCERTAIN", iyzicoPaymentId: null, message: "test" });
    vi.spyOn(iyzico, "inquire").mockResolvedValue({ result: "UNCERTAIN", iyzicoPaymentId: null, message: "test: 10051" });
    await reconciler.runOnce();
    const before = reconciler.overdueWatchedForms;
    expect(before).toBeTypeOf("number");

    await db.paymentAttempt.createMany({
      data: [
        watchedForm(FORM_WATCH_OVERDUE_AFTER_MS + 10 * 60_000),
        watchedForm(FORM_WATCH_OVERDUE_AFTER_MS + 60 * 60_000),
        watchedForm(FORM_WATCH_OVERDUE_AFTER_MS - 10 * 60_000), // henüz uzun sayılmaz
      ],
    });
    await reconciler.runOnce();

    expect(reconciler.overdueWatchedForms).toBe(before! + 2);
    expect(await store.countOverdueWatchedForms(new Date(Date.now() - FORM_WATCH_OVERDUE_AFTER_MS))).toBe(before! + 2);
  });
});
