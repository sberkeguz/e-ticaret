// Yönetici: yorum yapay zekâsı (çelişki kuyruğu, konu yönetimi, yorumun konusunu düzeltme). Yalnızca yönetici
// sayfalarından içe aktarılır. Sunucu: AdminReviewAiController.

import { request } from "./reviews";

export type MismatchState = "QUEUE" | "EXCLUDED" | "ADMIN_MISMATCH" | "ADMIN_OK";
export type TopicStatus = "PROPOSED" | "ACTIVE" | "CLOSED" | "REJECTED";

export interface MismatchItem {
    reviewId: number; productId: number; productName: string; rating: number; text: string; state: MismatchState;
    mismatchScore: number | null; sentimentPositive: number | null; analyzedAt: string; inputHash: string;
}
export interface MismatchPage { items: MismatchItem[]; total: number }
export interface Topic {
    id: number; code: string; name: string; status: TopicStatus; origin: "SEED" | "AI"; productTypes: string | null;
    keywords: string | null; proposedCount: number | null; mergedInto: number | null; reviewCount: number;
}
export interface TopicRef { id: number; name: string }
export interface ReviewAnalysis {
    reviewId: number; rating: number; text: string; inputHash: string; analyzed: boolean; mismatchState: string | null;
    mismatchScore: number | null; sentimentPositive: number | null; topicsFixed: boolean; topics: TopicRef[];
}

/** Yapay zekânın aç/kapat durumu. DISABLED: bu kurulumda düğme yok. */
export type ReviewAiState = "DISABLED" | "STARTING" | "ON" | "ERROR" | "NO_RESPONSE";
/** state: yapay zekâ servisinin durumu (hep açık istenir). summaryOn: özet yazarı düğmesi. */
export interface ReviewAiPower { state: ReviewAiState; summaryOn: boolean; pendingReviews: number }

export const fetchReviewAiPower = () => request<ReviewAiPower>("/api/admin/review-ai/power");
export const setReviewAiPower = (on: boolean) => request<ReviewAiPower>("/api/admin/review-ai/power", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ on }),
});

export const MISMATCH_PAGE_SIZE = 20;

export const MISMATCH_STATE_LABELS: Record<MismatchState, string> = {
    QUEUE: "Bekleyen (karar sizde)",
    EXCLUDED: "Otomatik çıkarılan (eski)",
    ADMIN_MISMATCH: "Çelişki dediklerim",
    ADMIN_OK: "Çelişki yok dediklerim",
};

export const TOPIC_STATUS_LABELS: Record<TopicStatus, string> = {
    PROPOSED: "Öneri", ACTIVE: "Açık", CLOSED: "Kapalı", REJECTED: "Reddedildi",
};

const MESSAGES: Record<string, string> = {
    REVIEW_CHANGED: "Yorum siz bakarken değişti. Liste yenilendi.",
    NOT_ANALYZED: "Yorumun bu hâli henüz incelenmedi.",
    NOT_PUBLISHED: "Yorum yayında değil ya da metni yok.",
    INVALID_TOPIC: "Seçilen konulardan biri yok ya da kapalı.",
    INVALID_NAME: "Konu adı 2-60 karakter olmalıdır.",
    DUPLICATE_NAME: "Bu adda açık bir konu zaten var.",
    TOPIC_NOT_FOUND: "Konu bulunamadı.",
    TOPIC_STATE: "Konu bu işlem için uygun durumda değil. Liste yenilendi.",
    INVALID_PARAMETER: "Gönderilen bilgi geçersiz.",
};

const post = <T,>(path: string, body?: unknown) =>
    request<T>(path, { method: "POST", body: body === undefined ? undefined : JSON.stringify(body) }, MESSAGES);

export function fetchMismatches(state: MismatchState, page: number) {
    const query = new URLSearchParams({ state, page: String(page), size: String(MISMATCH_PAGE_SIZE) });
    return request<MismatchPage>(`/api/admin/review-ai/mismatches?${query}`, {}, MESSAGES);
}
export const fetchMismatchCount = () => request<{ count: number }>("/api/admin/review-ai/mismatches/count");
/** decision: MISMATCH = yıldız ortalamaya girmez; NO_MISMATCH = sayılır. inputHash: yöneticinin gördüğü metin. */
export const decideMismatch = (reviewId: number, decision: "MISMATCH" | "NO_MISMATCH", inputHash: string) =>
    post<ReviewAnalysis>(`/api/admin/review-ai/mismatches/${reviewId}`, { decision, inputHash });

export const fetchReviewAnalysis = (reviewId: number) =>
    request<ReviewAnalysis>(`/api/admin/review-ai/reviews/${reviewId}`, {}, MESSAGES);
export const setReviewTopics = (reviewId: number, topicIds: number[], inputHash: string) =>
    request<ReviewAnalysis>(`/api/admin/review-ai/reviews/${reviewId}/topics`,
        { method: "PUT", body: JSON.stringify({ topicIds, inputHash }) }, MESSAGES);

export const fetchTopics = () => request<Topic[]>("/api/admin/review-ai/topics", {}, MESSAGES);
export const renameTopic = (id: number, name: string) => post<Topic>(`/api/admin/review-ai/topics/${id}/rename`, { name });
export const closeTopic = (id: number) => post<Topic>(`/api/admin/review-ai/topics/${id}/close`);
export const mergeTopic = (id: number, targetId: number) => post<Topic>(`/api/admin/review-ai/topics/${id}/merge`, { targetId });
export const approveTopic = (id: number) => post<Topic>(`/api/admin/review-ai/topics/${id}/approve`);
export const rejectTopic = (id: number) => post<Topic>(`/api/admin/review-ai/topics/${id}/reject`);

/** 0..1 olasılığı yüzde olarak yazar ("%87"); yoksa "—". */
export const percent = (value: number | null) => (value === null ? "—" : `%${Math.round(value * 100)}`);
