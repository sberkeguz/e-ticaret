import { timingSafeEqual } from "node:crypto";

/**
 * Gizli değeri (ör. Ödeme Formu token'ı) sabit sürede karşılaştırır: karşılaştırma süresi değerin
 * ne kadarının tuttuğunu sızdırmaz. Boş ya da eksik değer hiçbir zaman eşleşmez. UTF-8 bayt uzunlukları
 * farklıysa timingSafeEqual çağrılmadan false döner (uzunluk gizli sayılmaz; aynı desen:
 * InternalTokenGuard).
 */
export function sameSecret(expected: string | null | undefined, given: string | null | undefined): boolean {
  if (!expected || !given) {
    return false;
  }
  const expectedBytes = Buffer.from(expected, "utf8");
  const givenBytes = Buffer.from(given, "utf8");
  return expectedBytes.length === givenBytes.length && timingSafeEqual(expectedBytes, givenBytes);
}
