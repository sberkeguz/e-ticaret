import { apiFetch } from "./api";

/**
 * Misafir (hesapsız) siparişleri. Sipariş, ödeme başlatılınca sunucunun bir kez verdiği gizli takip
 * anahtarıyla açılır. Anahtar adresin # kısmında taşınır (/track/12#t=...): # kısmı sunucuya gitmez,
 * böylece sunucu ve vekil sunucu loglarına girmez. İstekte X-Order-Token başlığıyla gönderilir.
 * Bu tarayıcıda verilen son misafir siparişleri, menüden açılabilsin diye burada hatırlanır
 * (çıkış yapılınca ya da oturum düşünce diğer yerel verilerle birlikte silinir).
 */
export const GUEST_TOKEN_HEADER = "X-Order-Token";
const KEY = "guest-orders";
const MAX_REMEMBERED = 5;
const TOKEN_FORMAT = /^[A-Za-z0-9_-]{43}$/;

export interface GuestOrderLink {
    id: number;
    token: string;
}

export function rememberedGuestOrders(): GuestOrderLink[] {
    try {
        const value: unknown = JSON.parse(localStorage.getItem(KEY) ?? "null");
        if (!Array.isArray(value)) return [];
        return value.filter((item): item is GuestOrderLink =>
            typeof item?.id === "number" && typeof item?.token === "string" && TOKEN_FORMAT.test(item.token));
    } catch {
        return [];
    }
}

export function rememberGuestOrder(id: number, token: string): void {
    const rest = rememberedGuestOrders().filter((item) => item.id !== id);
    localStorage.setItem(KEY, JSON.stringify([{ id, token }, ...rest].slice(0, MAX_REMEMBERED)));
}

/** Takip sayfasının adresi; payment verilirse ödeme sonucu bandı gösterilir. */
export function trackPath(id: number | string, token: string, payment?: string): string {
    const query = payment ? `?payment=${encodeURIComponent(payment)}` : "";
    return `/track/${encodeURIComponent(id)}${query}#t=${token}`;
}

/** Adresin # kısmındaki takip anahtarı (#t=...); biçimi tutmuyorsa null. */
export function tokenFromHash(hash: string): string | null {
    const token = new URLSearchParams(hash.replace(/^#/, "")).get("t");
    return token && TOKEN_FORMAT.test(token) ? token : null;
}

/** Misafir ucu isteği: takip anahtarını başlığa ekler. */
export function guestFetch(path: string, token: string, options: RequestInit = {}): Promise<Response> {
    return apiFetch(path, { ...options, headers: { ...options.headers, [GUEST_TOKEN_HEADER]: token } });
}
