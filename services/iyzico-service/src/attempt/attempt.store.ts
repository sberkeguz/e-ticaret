import { Injectable } from "@nestjs/common";
import { randomUUID } from "node:crypto";
import { Prisma, type PaymentAttempt } from "../generated/prisma/client.js";
import { extraChargedOutboxRow, outboxRowFor } from "../events/payment-events.js";
import { PrismaService } from "../prisma.service.js";
import { AttemptStatus, canMoveTo, CHECKOUT_FORM_LIFETIME_MS, NOT_CHARGED_YET } from "./attempt-status.js";

export type { PaymentAttempt };
type Tx = Prisma.TransactionClient;

/** Bir geçişin hedefi ve onunla birlikte yazılacak alanlar. */
export interface Transition {
  to: AttemptStatus;
  note: string;
  iyzicoPaymentId?: string | null;
  failureReason?: string | null;
  /** iyzico Ödeme Formu token'ı (form başlatılınca yazılır). */
  checkoutToken?: string | null;
  /**
   * İzlenen form bitişi. Verilmezse record() kendisi belirler: token'lı deneme FAILED olurken form
   * ömrü dolmamışsa yazılır; izlenen FAILED satırdan çıkılırken NULL yapılır.
   */
  formWatchUntil?: Date | null;
}

export interface NewAttempt {
  /** Verilmezse üretilir. Kuyrukla gelen 2D isteğinde backend'in verdiği numara kullanılır. */
  id?: string;
  orderId: number;
  idempotencyKey: string;
  requestHash: string;
  amount: string;
  threeDS: boolean;
  traceId: string;
}

/**
 * Siparişin iyzico'ya sorulmamış canlı bir Ödeme Formu var: müşteri onu ödemiş olabilir, yeni deneme
 * açılmaz. Önce PaymentAttemptService formu sorar ve iptal edilebilecekleri `supersedable` olarak verir.
 */
export class FormNotVerifiedError extends Error {
  constructor(readonly formAttemptId: string) {
    super(`Sipariş için sorulmamış canlı ödeme formu var: deneme ${formAttemptId}`);
  }
}

export class AttemptNotFoundError extends Error {
  constructor(id: string) {
    super(`Ödeme denemesi bulunamadı: ${id}`);
  }
}

/**
 * Denemelerin veritabanı tarafı. Her public metot kendi kısa işlemidir (transaction):
 * iyzico çağrısı hiçbir zaman açık bir işlemin içinde yapılmaz (iade hariç, bkz. withLock).
 */
@Injectable()
export class AttemptStore {
  constructor(private readonly db: PrismaService) {}

  /**
   * Yeni deneme açar. Aynı siparişin henüz para çekme isteği gitmemiş eski denemesi varsa kilit
   * altında ona bakar:
   *  - CREATED ve kartlı 3D'nin AWAITING_3DS'i sorgusuz FAILED yapılır (kullanıcı 3D ekranını kapatıp
   *    tekrar deneyebilir; eski denemenin geç dönüşü para çekemez, çünkü confirm isteğini biz göndeririz).
   *  - Ödeme Formu AWAITING_3DS'i (token'lı) yalnız `supersedable` içindeyse FAILED yapılır; o zaman
   *    record() formu izlemeye alır (formWatchUntil). Değilse FormNotVerifiedError fırlar: form
   *    iyzico'ya sorulmadan iptal edilmez, çünkü müşteri formu gönderince para çekilir.
   *
   * Tekil anahtar veya "siparişte tek aktif deneme" kuralı çiğnenirse Prisma P2002 hatası fırlar.
   * Her iki hatada da işlem tümüyle geri alınır.
   */
  async create(input: NewAttempt, supersedable: readonly string[] = []): Promise<PaymentAttempt> {
    return this.db.$transaction(async (tx) => {
      for (const old of await lockByOrder(tx, input.orderId, NOT_CHARGED_YET)) {
        if (old.status === "AWAITING_3DS" && old.checkoutToken && !supersedable.includes(old.id)) {
          throw new FormNotVerifiedError(old.id);
        }
        await record(tx, old, {
          to: "FAILED",
          note: "Aynı sipariş için yeni deneme başladı",
          failureReason: "Yerine yeni bir deneme başladı.",
        });
      }
      const { attempt } = await insertAttempt(tx, input, "CREATED", null, "Deneme oluşturuldu");
      return attempt;
    });
  }

  /**
   * iyzico'ya gönderilmeyecek isteği doğrudan FAILED satırı olarak yazar: geçmiş ve PaymentFailed
   * outbox satırı aynı işlemde. Siparişin başka denemelerine dokunmaz (canlı formu iptal etmez;
   * FAILED aktif sayılmadığından meşgul siparişte de yazılabilir). Aynı numara/anahtar ikinci kez gelirse P2002.
   */
  async createRejected(input: NewAttempt, reason: string): Promise<PaymentAttempt> {
    return this.db.$transaction(async (tx) => {
      const { attempt, historyId } = await insertAttempt(tx, input, "FAILED", reason, "Kuyruktaki istek reddedildi");
      const outboxRow = outboxRowFor(attempt, historyId);
      if (outboxRow) {
        await tx.outboxMessage.create({ data: outboxRow });
      }
      return attempt;
    });
  }

  /**
   * Bizim göndereceğimiz para çekme isteğinden (3D confirm) önceki geçiş: deneme hâlâ `from`
   * durumundaysa, satır kilitliyken siparişte SUCCEEDED deneme var mı bakılır. Varsa `refusal`
   * (FAILED) yazılır, yoksa `transition`. Deneme `from`'da değilse null döner.
   * Geç ödenen form (settleLateForm) da bu satırı kilitleyip iptal ettiğinden ikisi sıralanır: ya
   * form önce yazılır ve burada SUCCEEDED görülür, ya da bu satır önce CONFIRM_SENT olur.
   */
  async moveUnlessOrderPaid(id: string, from: AttemptStatus, transition: Transition,
                            refusal: Transition): Promise<PaymentAttempt | null> {
    return this.db.$transaction(async (tx) => {
      const attempt = await lockById(tx, id);
      if (attempt.status !== from) {
        return null;
      }
      const paid = await tx.paymentAttempt.count({ where: { orderId: attempt.orderId, status: "SUCCEEDED" } });
      return record(tx, attempt, paid > 0 ? refusal : transition);
    });
  }

  /**
   * Token'lı FAILED form denemesini, iyzico formu "ödendi" deyince SUCCEEDED/VERIFYING yapar. Hedef
   * SUCCEEDED ise aynı işlemde siparişin henüz para çekme isteği gitmemiş kardeşleri (CREATED ve
   * kartlı 3D'nin AWAITING_3DS'i) FAILED yapılır: onların para çekme isteğini biz göndereceğimiz için
   * ikinci çekim böyle önlenir. Hedef VERIFYING ise (ödeme kesin değil) kardeşlere dokunulmaz. Bekleyen başka Ödeme Formu (token'lı AWAITING_3DS) iyzico'ya sorulmadan
   * iptal edilmez, dokunulmaz. Deneme artık token'lı FAILED değilse null döner, hiçbir şey değişmez.
   * Kısıt ihlalinde (P2002) kardeşlerin iptali de geri alınır.
   */
  async settleLateForm(id: string, transition: Transition): Promise<PaymentAttempt | null> {
    return this.db.$transaction(async (tx) => {
      const attempt = await lockById(tx, id);
      if (attempt.status !== "FAILED" || !attempt.checkoutToken) {
        return null;
      }
      const siblings = transition.to === "SUCCEEDED" ? await lockByOrder(tx, Number(attempt.orderId), NOT_CHARGED_YET) : [];
      for (const sibling of siblings) {
        if (sibling.id === id || (sibling.status === "AWAITING_3DS" && sibling.checkoutToken)) {
          continue;
        }
        await record(tx, sibling, {
          to: "FAILED",
          note: "Siparişin eski ödeme formu ödendi; bu deneme iptal edildi",
          failureReason: "Sipariş başka bir ödemeyle ödendi.",
        });
      }
      return record(tx, attempt, transition);
    });
  }

  /**
   * VERIFYING denemesi için iyzico kesin "para çekildi" dedi ama siparişin zaten başarılı bir ödemesi
   * var ("siparişte tek başarılı ödeme" indeksi SUCCEEDED'e izin vermez). Durum makinesi genişletilmez:
   * deneme VERIFYING'de kalır; ödeme numarası ve `reason` yazılır, geçmişe VERIFYING → VERIFYING
   * satırı ve AYNI işlemde bu satırın numarasıyla (yeni sıra) PaymentVerifying outbox satırı eklenir.
   * Deneme artık VERIFYING değilse ya da sebep aynı ödeme numarasıyla zaten yazılmışsa (olay önceden
   * yayınlandı) null döner ve hiçbir şey yazılmaz: her doğrulama turunda aynı olay tekrar yayınlanmaz.
   */
  async noteSecondPayment(id: string, iyzicoPaymentId: string | null, note: string,
                          reason: string): Promise<PaymentAttempt | null> {
    return this.db.$transaction(async (tx) => {
      const attempt = await lockById(tx, id);
      if (attempt.status !== "VERIFYING") {
        return null;
      }
      const paymentId = iyzicoPaymentId ?? attempt.iyzicoPaymentId;
      if (attempt.failureReason === limit(reason) && attempt.iyzicoPaymentId === paymentId) {
        return null;
      }
      const now = new Date();
      const updated = await tx.paymentAttempt.update({
        where: { id },
        data: { iyzicoPaymentId: paymentId, failureReason: limit(reason), updatedAt: now },
      });
      const historyRow = await tx.paymentAttemptEvent.create({
        data: { attemptId: id, fromStatus: "VERIFYING", toStatus: "VERIFYING", note: limit(note), occurredAt: now },
      });
      const outboxRow = outboxRowFor(updated, Number(historyRow.id));
      if (outboxRow) {
        await tx.outboxMessage.create({ data: outboxRow });
      }
      return updated;
    });
  }

  /**
   * Token'lı FAILED form ödenmiş (ya da ödeme numaralı belirsiz cevapla ödenmiş olabilir) ama siparişin
   * indeksleri SUCCEEDED/VERIFYING'e izin vermedi. Deneme FAILED kalır; ödeme numarası ve `reason`
   * yazılır, geçmişe FAILED → FAILED satırı ve AYNI işlemde bu satırın numarasıyla (yeni sıra)
   * PaymentExtraCharged outbox satırı eklenir. İzleme bitmişse yeniden başlatılır (bitiş = şimdi):
   * engel kalkınca mutabakat formu normal yoldan SUCCEEDED/VERIFYING yapabilir.
   * Tekrar yayın koruması: aynı ödeme numarası ve aynı sebep zaten yazılıysa (olay önceden yayınlandı)
   * yalnızca izleme sürdürülür, null döner. Deneme artık token'lı FAILED değilse de null döner.
   */
  async noteExtraCharge(id: string, iyzicoPaymentId: string | null, note: string,
                        reason: string): Promise<PaymentAttempt | null> {
    return this.db.$transaction(async (tx) => {
      const attempt = await lockById(tx, id);
      if (attempt.status !== "FAILED" || !attempt.checkoutToken) {
        return null;
      }
      const formWatchUntil = attempt.formWatchUntil ?? new Date();
      const paymentId = iyzicoPaymentId ?? attempt.iyzicoPaymentId;
      if (attempt.failureReason === limit(reason) && attempt.iyzicoPaymentId === paymentId) {
        if (attempt.formWatchUntil == null) {
          await tx.paymentAttempt.update({ where: { id }, data: { formWatchUntil } });
        }
        return null;
      }
      const now = new Date();
      const updated = await tx.paymentAttempt.update({
        where: { id },
        data: { iyzicoPaymentId: paymentId, failureReason: limit(reason), formWatchUntil, updatedAt: now },
      });
      const historyRow = await tx.paymentAttemptEvent.create({
        data: { attemptId: id, fromStatus: "FAILED", toStatus: "FAILED", note: limit(note), occurredAt: now },
      });
      await tx.outboxMessage.create({ data: extraChargedOutboxRow(updated, Number(historyRow.id)) });
      return updated;
    });
  }

  /**
   * Satır kilidiyle geçiş yapar, ama yalnızca deneme hâlâ `from` durumundaysa.
   * Başka bir istek önce davrandıysa null döner ve hiçbir şey değişmez.
   */
  async move(id: string, from: AttemptStatus, transition: Transition): Promise<PaymentAttempt | null> {
    return this.db.$transaction(async (tx) => {
      const attempt = await lockById(tx, id);
      if (attempt.status !== from) {
        return null;
      }
      return record(tx, attempt, transition);
    });
  }

  /**
   * Satırı kilitler ve kilit açıkken işi yapar. Yalnızca iade için: iyzico çağrısı kilit
   * içinde yapılır ki aynı ödeme iki kez iade edilemesin.
   */
  async withLock<T>(id: string, work: (attempt: PaymentAttempt, tx: Tx) => Promise<T>): Promise<T> {
    return this.db.$transaction(async (tx) => work(await lockById(tx, id), tx), { timeout: 120_000 });
  }

  async get(id: string): Promise<PaymentAttempt> {
    const attempt = await this.db.paymentAttempt.findUnique({ where: { id } });
    if (!attempt) {
      throw new AttemptNotFoundError(id);
    }
    return attempt;
  }

  async findByIdempotencyKey(idempotencyKey: string): Promise<PaymentAttempt | null> {
    return this.db.paymentAttempt.findUnique({ where: { idempotencyKey } });
  }

  /** Siparişin ödenebilir olabilecek formları: bekleyen (AWAITING_3DS + token) ve izlenen (FAILED + formWatchUntil). */
  async findLiveForms(orderId: number): Promise<PaymentAttempt[]> {
    return this.db.paymentAttempt.findMany({
      where: {
        orderId: BigInt(orderId),
        OR: [
          { status: "AWAITING_3DS", checkoutToken: { not: null } },
          { status: "FAILED", formWatchUntil: { not: null } },
        ],
      },
      orderBy: { createdAt: "asc" },
    });
  }

  /**
   * Mutabakat işi için: izlenen formlar, dönüşümlü. Hiç sorulmamış olanlar önce, sonra en uzun
   * süredir sorulmamış olan (formWatchCheckedAt). Dönen satırların formWatchCheckedAt'i hemen
   * "şimdi" yapılır: sonucu kesinleşmeyen eski formlar bir sonraki turda sıranın sonuna geçer,
   * yenileri aç bırakmaz (sorgu hata verse bile sıra ilerler).
   */
  async findWatchedForms(limit = 50): Promise<PaymentAttempt[]> {
    const forms = await this.db.paymentAttempt.findMany({
      where: { status: "FAILED", formWatchUntil: { not: null } },
      orderBy: [{ formWatchCheckedAt: { sort: "asc", nulls: "first" } }, { createdAt: "asc" }],
      take: limit,
    });
    if (forms.length > 0) {
      await this.db.paymentAttempt.updateMany({
        where: { id: { in: forms.map((form) => form.id) } },
        data: { formWatchCheckedAt: new Date() },
      });
    }
    return forms;
  }

  /** İzleme bitişi `before`'dan önce olduğu hâlde hâlâ izlenen (sonucu kesinleşmeyen) form sayısı. */
  async countOverdueWatchedForms(before: Date): Promise<number> {
    return this.db.paymentAttempt.count({ where: { status: "FAILED", formWatchUntil: { lt: before } } });
  }

  /**
   * İzlemeyi bitirir (iyzico kesin "kayıt yok / reddedildi" dedi). Durum zaten FAILED olduğu ve
   * PaymentFailed daha önce yayınlandığı için outbox'a yeni olay YAZILMAZ; yalnız geçmişe not düşülür.
   * Deneme bu arada izlenen FAILED olmaktan çıktıysa null döner.
   */
  async endFormWatch(id: string, note: string): Promise<PaymentAttempt | null> {
    return this.db.$transaction(async (tx) => {
      const attempt = await lockById(tx, id);
      if (attempt.status !== "FAILED" || attempt.formWatchUntil == null) {
        return null;
      }
      const now = new Date();
      const updated = await tx.paymentAttempt.update({ where: { id }, data: { formWatchUntil: null, updatedAt: now } });
      await tx.paymentAttemptEvent.create({
        data: { attemptId: id, fromStatus: "FAILED", toStatus: "FAILED", note: limit(note), occurredAt: now },
      });
      return updated;
    });
  }

  /** Mutabakat işi için: belli bir süredir aynı durumda bekleyen denemeler. */
  async findStuck(olderThan: Partial<Record<AttemptStatus, Date>>, limit = 50): Promise<PaymentAttempt[]> {
    const conditions = Object.entries(olderThan).map(([status, before]) => ({
      status: status as AttemptStatus,
      updatedAt: { lt: before },
    }));
    if (conditions.length === 0) {
      return [];
    }
    return this.db.paymentAttempt.findMany({ where: { OR: conditions }, orderBy: { updatedAt: "asc" }, take: limit });
  }

  async events(id: string) {
    return this.db.paymentAttemptEvent.findMany({ where: { attemptId: id }, orderBy: { id: "asc" } });
  }
}

/**
 * Durumu değiştirir ve geçmişe bir satır yazar. Açık bir işlemin içinde çalışır.
 *
 * İzlenen form kuralları:
 *  - Hedef FAILED, denemenin Ödeme Formu token'ı var ve form ömrü (createdAt + CHECKOUT_FORM_LIFETIME_MS)
 *    dolmamışsa formWatchUntil yazılır: müşteri o formu hâlâ ödeyebilir, mutabakat izler.
 *  - FAILED → SUCCEEDED/VERIFYING yalnız token'lı (Ödeme Formu) denemede olur, izleme bitmiş olsa da:
 *    iyzico'nun "form ödendi" cevabı reddedilmez. Çıkarken formWatchUntil ve (yenisi verilmediyse)
 *    eski başarısızlık sebebi temizlenir.
 */
export async function record(tx: Tx, attempt: PaymentAttempt, transition: Transition): Promise<PaymentAttempt> {
  const failedForm = attempt.status === "FAILED" && attempt.checkoutToken != null;
  if (!canMoveTo(attempt.status, transition.to, failedForm)) {
    throw new Error(`Geçersiz geçiş: ${attempt.status} → ${transition.to} (deneme ${attempt.id})`);
  }
  const now = new Date();
  let formWatchUntil: Date | null | undefined = transition.formWatchUntil;
  if (formWatchUntil === undefined) {
    if (failedForm) {
      formWatchUntil = null;
    } else if (transition.to === "FAILED") {
      formWatchUntil = formWatchEnd(attempt, transition, now);
    }
  }
  const updated = await tx.paymentAttempt.update({
    where: { id: attempt.id },
    data: {
      status: transition.to,
      updatedAt: now,
      ...(transition.iyzicoPaymentId != null && { iyzicoPaymentId: transition.iyzicoPaymentId }),
      ...(transition.checkoutToken != null && { checkoutToken: transition.checkoutToken }),
      ...(failedForm && { failureReason: null }),
      ...(transition.failureReason != null && { failureReason: limit(transition.failureReason) }),
      ...(formWatchUntil !== undefined && { formWatchUntil }),
    },
  });
  const historyRow = await tx.paymentAttemptEvent.create({
    data: {
      attemptId: attempt.id,
      fromStatus: attempt.status,
      toStatus: transition.to,
      note: limit(transition.note),
      occurredAt: now,
    },
  });
  // Outbox: olay, durum değişikliğiyle AYNI işlemde yazılır. İşlem geri alınırsa olay da
  // yazılmamış olur; işlem tamamlanırsa olay kaybolmaz (relay mutlaka gönderir).
  // Sıra numarası: geçmiş satırının numarası. Sürekli artar; dinleyici eskisini yenisinden ayırabilir.
  const outboxRow = outboxRowFor(updated, Number(historyRow.id));
  if (outboxRow) {
    await tx.outboxMessage.create({ data: outboxRow });
  }
  return updated;
}

/** Token'lı deneme FAILED olurken form hâlâ ödenebilirse izleme bitişi; değilse undefined (yazılmaz). */
function formWatchEnd(attempt: PaymentAttempt, transition: Transition, now: Date): Date | undefined {
  if (!(transition.checkoutToken ?? attempt.checkoutToken)) {
    return undefined;
  }
  const end = new Date(attempt.createdAt.getTime() + CHECKOUT_FORM_LIFETIME_MS);
  return end > now ? end : undefined;
}

/** Yeni deneme satırı ve ilk geçmiş satırı. Açık bir işlemin içinde çalışır. */
async function insertAttempt(tx: Tx, input: NewAttempt, status: "CREATED" | "FAILED", failureReason: string | null,
                             note: string): Promise<{ attempt: PaymentAttempt; historyId: number }> {
  const now = new Date();
  const attempt = await tx.paymentAttempt.create({
    data: {
      id: input.id ?? randomUUID(),
      orderId: BigInt(input.orderId),
      idempotencyKey: input.idempotencyKey,
      requestHash: input.requestHash,
      amount: new Prisma.Decimal(input.amount),
      currency: "TRY",
      threeDS: input.threeDS,
      status,
      failureReason: failureReason == null ? null : limit(failureReason),
      traceId: input.traceId,
      createdAt: now,
      updatedAt: now,
    },
  });
  const history = await tx.paymentAttemptEvent.create({
    data: { attemptId: attempt.id, fromStatus: null, toStatus: status, note, occurredAt: now },
  });
  return { attempt, historyId: Number(history.id) };
}

/** SELECT ... FOR UPDATE: aynı denemeyi aynı anda iki istek değiştiremez. */
async function lockById(tx: Tx, id: string): Promise<PaymentAttempt> {
  const rows = await tx.$queryRaw<{ id: string }[]>`
      SELECT id FROM "iyzico"."payment_attempts" WHERE id = ${id}::uuid FOR UPDATE`;
  if (rows.length === 0) {
    throw new AttemptNotFoundError(id);
  }
  return tx.paymentAttempt.findUniqueOrThrow({ where: { id } });
}

async function lockByOrder(tx: Tx, orderId: number, statuses: readonly AttemptStatus[]): Promise<PaymentAttempt[]> {
  const rows = await tx.$queryRaw<{ id: string }[]>`
      SELECT id FROM "iyzico"."payment_attempts"
      WHERE order_id = ${orderId} AND status::text = ANY(${[...statuses]}) FOR UPDATE`;
  if (rows.length === 0) {
    return [];
  }
  return tx.paymentAttempt.findMany({ where: { id: { in: rows.map((row) => row.id) } } });
}

/** Tekil kısıt ihlali mi? (Postgres 23505 → Prisma P2002) */
export function isUniqueViolation(error: unknown): boolean {
  if (error instanceof Prisma.PrismaClientKnownRequestError && error.code === "P2002") {
    return true;
  }
  return String((error as { message?: string })?.message ?? "").includes("23505");
}

function limit(text: string): string {
  return text.length <= 500 ? text : text.slice(0, 500);
}
