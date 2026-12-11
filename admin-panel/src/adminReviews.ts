// Yönetici yorum moderasyonu: API çağrıları ve etiketler. Yalnızca yönetici sayfalarından içe aktarılır
// (mağaza paketine girmez). Cevap biçimleri: src/types/reviews.ts (P8 varsayımı).

import { request } from "./reviews";
import type { AdminReviewPage, FilterMatchType, RejectReason, ReviewFilterTerm } from "./types/reviews";

export const ADMIN_REVIEW_PAGE_SIZE = 20;

/** Yorum durumları değişince (yayımla, reddet, gizle…) menüdeki bekleyen yorum rozeti yeniden sayılır. */
export const PENDING_CHANGED_EVENT = "reviews-pending-changed";
export const notifyPendingChanged = (): void => { window.dispatchEvent(new Event(PENDING_CHANGED_EVENT)); };

/** Filtrenin yakaladığı sebep kodu → yöneticiye gösterilecek kısa metin (yakalanan kelimenin kendisi gelmez). */
const FILTER_REASON_LABELS: Record<string, string> = {
    PROFANITY: "uygunsuz ifade",
    PROFANITY_SEVERE: "kesin küfür (otomatik ret)",
    LINK: "bağlantı içeriyor",
    CONTACT: "kişisel iletişim bilgisi içeriyor",
    REPEATED_CHARS: "art arda tekrar eden karakter",
    ALL_CAPS: "tamamı büyük harf",
    AI_OFFENSIVE: "yapay zekâ: kötü içerik şüphesi",
    AI_OFF_PRODUCT: "yapay zekâ: ürünle ilgisiz olabilir",
};

export const filterReasonLabel = (code: string): string => FILTER_REASON_LABELS[code] ?? "diğer";

export const MATCH_TYPE_LABELS: Record<FilterMatchType, string> = {
    WORD: "Tam kelime",
    PREFIX: "Kelime başı",
    EXACT: "Tam kelime (Türkçe harfiyle)",
};

export interface AdminReviewQuery {
    status: string;
    productId: string;
    rating: string;
    from: string;
    to: string;
    page: number;
}

export function fetchAdminReviews(query: AdminReviewQuery) {
    const params = new URLSearchParams();
    (["status", "productId", "rating", "from", "to"] as const).forEach((name) => { if (query[name]) params.set(name, query[name]); });
    params.set("page", String(query.page));
    params.set("size", String(ADMIN_REVIEW_PAGE_SIZE));
    return request<AdminReviewPage>(`/api/admin/reviews?${params}`);
}

/** Moderasyon işlemleri. 409 (durum bu işleme uygun değil) çağıran tarafından ayrıca ele alınır. */
export const hideReview = (id: number, note: string) =>
    request<unknown>(`/api/admin/reviews/${id}/hide`, { method: "POST", body: JSON.stringify({ note }) });
export const restoreReview = (id: number) => request<unknown>(`/api/admin/reviews/${id}/restore`, { method: "POST" });
/** updatedAt: yöneticinin gördüğü sürüm; yorum o andan sonra değiştiyse sunucu 409 döner. */
export const publishReview = (id: number, updatedAt: string) =>
    request<unknown>(`/api/admin/reviews/${id}/publish`, { method: "POST", body: JSON.stringify({ expectedUpdatedAt: updatedAt }) });
/** Birden fazla sebep gönderilebilir; sunucu en az birini ister. */
export const rejectReview = (id: number, reasons: RejectReason[], updatedAt: string) =>
    request<unknown>(`/api/admin/reviews/${id}/reject`, { method: "POST", body: JSON.stringify({ reasons, expectedUpdatedAt: updatedAt }) });

export const fetchPendingCount = () => request<{ count: number }>("/api/admin/reviews/pending-count");

export const fetchFilterTerms = () => request<ReviewFilterTerm[]>("/api/admin/review-filter-terms");
export const addFilterTerm = (term: string, matchType: FilterMatchType, severe: boolean) =>
    request<ReviewFilterTerm>("/api/admin/review-filter-terms", { method: "POST", body: JSON.stringify({ term, matchType, severe }) });
/** Kesin küfür işareti: açıkken eşleşen yorum yöneticiye sorulmadan reddedilir. */
export const setFilterTermSevere = (id: number, severe: boolean) =>
    request<ReviewFilterTerm>(`/api/admin/review-filter-terms/${id}`, { method: "PATCH", body: JSON.stringify({ severe }) });
export const deleteFilterTerm = (id: number) => request<null>(`/api/admin/review-filter-terms/${id}`, { method: "DELETE" });
