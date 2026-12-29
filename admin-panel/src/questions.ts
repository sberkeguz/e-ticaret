import { type ReviewTopicCount, request } from "./reviews";

/** Soru-cevap uçları. Soru herkese (misafir dahil) açık; admin cevaplayınca mağazada görünür. */

export const QUESTION_MIN = 10;
export const QUESTION_MAX = 500;
export const ANSWER_MAX = 2000;
export const QUESTION_PAGE_SIZE = 10;

export interface PublicQuestion { id: number; question: string; askerName: string; askedAt: string; answer: string; answeredAt: string }
export type QuestionStatus = "PENDING" | "PUBLISHED" | "REJECTED";
export interface OwnQuestion { id: number; question: string; askedAt: string; status: QuestionStatus }
export interface QuestionPage { items: PublicQuestion[]; total: number; page: number; size: number; mine: OwnQuestion[] }

export interface AdminQuestion {
    id: number; productId: number; productName: string; userId: number | null; askerName: string;
    question: string; answer: string | null; status: QuestionStatus; askedAt: string; answeredAt: string | null;
    /** İyimser kilit: işlem isteği bu sürümü taşır; başka admin değiştirdiyse 409 QUESTION_CHANGED. */
    version: number;
    /** Yapay zekâ etiketi (yalnızca admine). Eski sorularda kelime filtresi etiketleri de olabilir. */
    filterReasons: string[];
    /** Küfür yapay zekâsının puanı (0..1); henüz sorulmadıysa null. */
    offensiveScore: number | null;
    /** Yöneticinin "küfür var mı?" kararı (yapay zekânın eğitimi için); verilmediyse null. */
    offensiveVerdict: boolean | null;
}

/** Soru etiketlerinin admin ekranındaki adları (AI_OFFENSIVE dışındakiler 2026-12-18 öncesinden kalma). */
export const FILTER_REASON_LABEL: Record<string, string> = {
    PROFANITY_SEVERE: "Ağır küfür (otomatik reddedildi)",
    PROFANITY: "Küfür",
    LINK: "Link",
    CONTACT: "İletişim bilgisi",
    REPEATED_CHARS: "Tekrarlı harf",
    ALL_CAPS: "Tamamı büyük harf",
    AI_OFFENSIVE: "Yapay zekâ: küfür olabilir",
};
export interface AdminQuestionPage { items: AdminQuestion[]; total: number; page: number; size: number }

const MESSAGES: Record<string, string> = {
    RATE_LIMITED: "Çok fazla soru gönderdiniz. Lütfen bir saat sonra tekrar deneyin.",
    BAD_REQUEST: `Soru en az ${QUESTION_MIN}, en çok ${QUESTION_MAX} karakter olmalı.`,
    RESOURCE_NOT_FOUND: "Ürün ya da soru bulunamadı.",
    INVALID_TEXT: "Metin geçersiz karakter içeriyor.",
};

/** Karakter sayısı sunucuyla aynı ölçüyle (Unicode kod noktası, baştaki/sondaki boşluk sayılmaz). */
export const questionLength = (text: string) => [...text.trim()].length;

/** topic: yalnızca bu konudaki sorular (açık konu id'si) ya da null. */
export const fetchQuestions = (productId: number, page: number, topic: number | null = null) =>
    request<QuestionPage>(`/api/products/${productId}/questions?page=${page}&size=${QUESTION_PAGE_SIZE}${topic ? `&topic=${topic}` : ""}`,
        {}, MESSAGES, "questions");

/** Konu süzgeci: ürünün cevaplanmış sorularında geçen konular (konuları yapay zekâ verir). */
export const fetchQuestionTopics = (productId: number) =>
    request<ReviewTopicCount[]>(`/api/products/${productId}/questions/topics`, {}, MESSAGES, "questions");

export const askQuestion = (productId: number, question: string) =>
    request<{ id: number; status: QuestionStatus }>(`/api/products/${productId}/questions`,
        { method: "POST", body: JSON.stringify({ question }) }, MESSAGES, "questions");

// ---- Admin ----

/** BAD_REQUEST burada eşlenmez: birden çok sebebi var (cevap uzunluğu, eksik sürüm); genel 400 metni gösterilir. */
const ADMIN_MESSAGES: Record<string, string> = {
    RESOURCE_NOT_FOUND: "Soru bulunamadı.",
    INVALID_TEXT: "Cevap geçersiz karakter içeriyor.",
    QUESTION_CHANGED: "Bu soru siz bakarken başka bir yönetici tarafından değiştirildi. Liste yenilendi; lütfen tekrar kontrol edin.",
};

export const fetchAdminQuestions = (status: QuestionStatus, page: number) =>
    request<AdminQuestionPage>(`/api/admin/questions?status=${status}&page=${page}&size=20`, {}, ADMIN_MESSAGES);

export const fetchPendingQuestionCount = () => request<{ count: number }>("/api/admin/questions/pending-count");

export const answerQuestion = (id: number, answer: string, version: number) =>
    request<AdminQuestion>(`/api/admin/questions/${id}/answer`, { method: "PUT", body: JSON.stringify({ answer, version }) }, ADMIN_MESSAGES);

export const rejectQuestion = (id: number, version: number) =>
    request<AdminQuestion>(`/api/admin/questions/${id}/reject`, { method: "PUT", body: JSON.stringify({ version }) }, ADMIN_MESSAGES);

export const sendOffensiveVerdict = (id: number, offensive: boolean) =>
    request<AdminQuestion>(`/api/admin/questions/${id}/offensive-verdict`, { method: "PUT", body: JSON.stringify({ offensive }) }, ADMIN_MESSAGES);

export function formatDate(iso: string | null): string {
    if (!iso) return "";
    return new Date(iso).toLocaleDateString("tr-TR", { day: "numeric", month: "long", year: "numeric" });
}
