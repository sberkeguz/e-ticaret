import { AttemptStatus } from "../generated/prisma/enums.js";

export { AttemptStatus };

/**
 * Ödeme denemesinin durum makinesi.
 *
 *   2D:  CREATED → SENT → SUCCEEDED | FAILED | VERIFYING
 *   3D:  CREATED → SENT → AWAITING_3DS → CONFIRM_SENT → SUCCEEDED | FAILED | VERIFYING
 *        VERIFYING → SUCCEEDED | FAILED | REFUNDED   (iyzico'ya sorularak çözülür)
 *          Sipariş zaten SUCCEEDED iken iyzico "çekildi" derse durum VERIFYING kalır; ödeme numarası ve
 *          "ikinci başarılı ödeme" sebebi bir kez yazılıp PaymentVerifying yeniden yayınlanır
 *          (bkz. AttemptStore.noteSecondPayment). Bu bir durum geçişi değildir, canMoveTo'dan geçmez.
 *        SUCCEEDED → REFUNDED
 *   Ödeme Formu: 3D ile aynı yol (AWAITING_3DS = müşteri formu dolduruyor).
 *   Ödeme Formu geç ödenirse: FAILED → SUCCEEDED | VERIFYING
 *        Yalnız token'lı (checkout_token dolu) FAILED denemede (bkz. AttemptStore.record): iyzico formu
 *        "ödendi" derse o cevap reddedilmez; izleme (form_watch_until) bitmiş olsa bile. İzleme yalnız
 *        mutabakatın formu ne zaman kendiliğinden soracağını belirler. Kartlı 3D/2D FAILED (token'sız) son durumdur.
 *
 * SENT ve CONFIRM_SENT "iyzico'ya para çekme isteği gitti" demektir. Bu durumlarda
 * cevap gelmezse istek tekrar gönderilmez; deneme VERIFYING olur ve iyzico'ya sorulur.
 */
const NEXT: Record<AttemptStatus, readonly AttemptStatus[]> = {
  CREATED: ["SENT", "FAILED"],
  SENT: ["AWAITING_3DS", "SUCCEEDED", "FAILED", "VERIFYING"],
  AWAITING_3DS: ["CONFIRM_SENT", "FAILED"],
  CONFIRM_SENT: ["SUCCEEDED", "FAILED", "VERIFYING"],
  VERIFYING: ["SUCCEEDED", "FAILED", "REFUNDED"],
  SUCCEEDED: ["REFUNDED"],
  FAILED: [], // Ödeme Formu istisnası: PAID_FORM_NEXT
  REFUNDED: [],
};

/** Token'lı FAILED form denemesinin, iyzico formu "ödendi" derse gidebileceği durumlar. */
const PAID_FORM_NEXT: readonly AttemptStatus[] = ["SUCCEEDED", "VERIFYING"];

/** `checkoutForm`: denemenin Ödeme Formu token'ı var (FAILED olsa bile iyzico'da ödenmiş olabilir). */
export function canMoveTo(from: AttemptStatus, to: AttemptStatus, checkoutForm = false): boolean {
  if (from === "FAILED" && checkoutForm) {
    return PAID_FORM_NEXT.includes(to);
  }
  return NEXT[from].includes(to);
}

/** Siparişi meşgul eden durumlar. Veritabanında sipariş başına en fazla bir tane olabilir. */
export const ACTIVE: readonly AttemptStatus[] = ["CREATED", "SENT", "AWAITING_3DS", "CONFIRM_SENT", "VERIFYING"];

/**
 * Bu servis henüz para çekme isteği göndermemiş aktif durumlar. Yeni bir deneme bunları yalnız şu
 * durumda sorgusuz iptal edebilir: CREATED ve kartlı 3D'nin AWAITING_3DS'i (para ancak bizim
 * göndereceğimiz confirm isteğiyle çekilir). Ödeme Formu AWAITING_3DS'te ise para müşteri formu
 * gönderince çekilir; o deneme iyzico'ya sorulmadan iptal edilemez (bkz. AttemptStore.create).
 */
export const NOT_CHARGED_YET: readonly AttemptStatus[] = ["CREATED", "AWAITING_3DS"];

/** Bu durumdaki bir denemeyi aynı anahtarla tekrar sormak "hâlâ işleniyor" cevabı alır. */
export const IN_FLIGHT: readonly AttemptStatus[] = ["CREATED", "SENT", "AWAITING_3DS", "CONFIRM_SENT"];

/**
 * iyzico Ödeme Formu token'ı yaklaşık 30 dk ödenebilir kalır; birkaç dakika pay bırakılır.
 * iyzico'da formu iptal eden bir API yoktur: bu süre dolana kadar müşteri formu ödeyebilir.
 */
export const CHECKOUT_FORM_LIFETIME_MS = 35 * 60_000;
