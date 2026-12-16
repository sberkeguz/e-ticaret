// Ürün yorumları: API çağrıları, biçimlendirme, hata metinleri ve sayfalar arası paylaşılan durum.
// Bütün çağrılar apiFetch ile yapılır. Yorum uçlarının 401/403 cevaplarında `code` dolu gelir,
// bu yüzden "satın almadınız" gibi cevaplar oturumu kapatmaz (apiFetch yalnızca kodsuz 401/403'te kapatır).

import { useEffect, useState, useSyncExternalStore } from "react";
import { apiFetch, SessionEndedError } from "./api";
import { currentPath, loginPath } from "./loginRedirect";
import { isLoggedIn } from "./session";
import type { ApiError } from "./types/api";
import type {
    MyReviewRef, MyReviewState, OwnReview, RejectReason, ReviewPage, ReviewRequest, ReviewSort, ReviewStatus,
    ReviewSummary, VoteResponse,
} from "./types/reviews";

export const REVIEW_PAGE_SIZE = 10;
export const REVIEW_TEXT_MIN = 10;
export const REVIEW_TEXT_MAX = 2000;

export const REVIEW_SORTS: { value: ReviewSort; label: string }[] = [
    { value: "newest", label: "En yeni" },
    { value: "highest", label: "En yüksek" },
    { value: "lowest", label: "En düşük" },
    { value: "helpful", label: "En faydalı" },
];

/** URL'deki sıralama değeri; tanınmayan ya da boş değer varsayılan "En yeni" olur. */
export function parseSort(value: string | null): ReviewSort {
    return REVIEW_SORTS.some((option) => option.value === value) ? value as ReviewSort : "newest";
}

/** URL'deki yıldız süzgeci; 1–5 dışındaki değer süzgeç yok (null) sayılır. */
export function parseStar(value: string | null): number | null {
    const star = Number(value);
    return Number.isInteger(star) && star >= 1 && star <= 5 ? star : null;
}

// ---- Metinler ----

export const TEXTS = {
    loadFailed: "Değerlendirmeler şu anda yüklenemedi.",
    noRatings: "Henüz değerlendirme yok",
    loginToReview: "Değerlendirme yazmak için giriş yapın",
    loginToVote: "Oy vermek için giriş yapmalısınız.",
    ownVote: "Kendi değerlendirmenize oy veremezsiniz.",
    adminVote: "Yönetici hesabıyla oy verilemez.",
    notPurchased: "Yalnızca bu ürünü satın alıp teslim alan müşteriler değerlendirme yapabilir.",
    notDelivered: "Ürün teslim edildikten sonra değerlendirme yapabilirsiniz.",
    alreadyReviewed: "Bu ürünü zaten değerlendirdiniz. Mevcut değerlendirmenizi düzenleyebilirsiniz.",
    hiddenByAdmin: "Bu değerlendirme yönetici tarafından yayından kaldırıldı.",
    inReview: "Değerlendirmeniz inceleniyor; uygun bulunursa yayımlanacaktır.",
    published: "Değerlendirmeniz yayımlandı.",
    deleted: "Değerlendirmeniz silindi.",
    deleteConfirm: "Değerlendirmeniz silinecek. Emin misiniz?",
    ratingRequired: "Lütfen 1 ile 5 arasında puan verin.",
    textTooShort: `Yorum en az ${REVIEW_TEXT_MIN} karakter olmalı.`,
    textTooLong: `Yorum en fazla ${REVIEW_TEXT_MAX} karakter olabilir.`,
    rateLimited: "Çok fazla işlem yaptınız, lütfen biraz bekleyin.",
    network: "Bağlantı kurulamadı. Lütfen tekrar deneyin.",
} as const;

/** Moderasyonda durum başka biri tarafından değiştirilmiş (409 INVALID_TRANSITION). */
export const CONFLICT_MESSAGE = "Bu yorumun durumu değişmiş. Liste yenilendi.";

/**
 * Hata kodu → kullanıcıya gösterilecek Türkçe metin (mağaza ve yönetici uçlarının bütün kodları).
 * Tanınmayan kodda HTTP durumuna göre genel metin seçilir.
 */
const CODE_MESSAGES: Record<string, string> = {
    // Mağaza: yazma
    REVIEW_ALREADY_EXISTS: TEXTS.alreadyReviewed,
    REVIEW_HIDDEN_BY_ADMIN: TEXTS.hiddenByAdmin,
    REVIEW_NOT_ELIGIBLE: TEXTS.notPurchased,
    REVIEW_NOT_DELIVERED: TEXTS.notDelivered,
    ADMIN_CANNOT_REVIEW: "Yönetici hesabıyla değerlendirme yazılamaz.",
    REVIEW_FORBIDDEN: "Bu değerlendirme üzerinde işlem yapamazsınız.",
    REVIEW_NOT_FOUND: "Değerlendirme bulunamadı; silinmiş ya da yayından kaldırılmış olabilir.",
    INVALID_RATING: TEXTS.ratingRequired,
    INVALID_TEXT: `Yorum ${REVIEW_TEXT_MIN} ile ${REVIEW_TEXT_MAX} karakter arasında olmalı (görünmez karakterler sayılmaz) ve geçersiz karakter içermemeli.`,
    INVALID_NAME_DISPLAY: "Görünen isim seçeneği geçersiz. Lütfen seçeneklerden birini işaretleyin.",
    MALFORMED_REQUEST: "Gönderilen bilgiler okunamadı. Lütfen sayfayı yenileyip tekrar deneyin.",
    // Mağaza: oy ve liste
    CANNOT_VOTE_OWN: TEXTS.ownVote,
    ADMIN_CANNOT_VOTE: TEXTS.adminVote,
    INVALID_PARAMETER: "Seçilen süzgeç geçersiz. Lütfen sayfayı yenileyip tekrar deneyin.",
    INVALID_SORT: "Sıralama seçeneği geçersiz. Lütfen sayfayı yenileyip tekrar deneyin.",
    INVALID_CURSOR: "Yorumların devamı yüklenemedi. Lütfen listeyi yenileyin.",
    RATE_LIMITED: TEXTS.rateLimited,
    // Yönetici
    INVALID_TRANSITION: CONFLICT_MESSAGE,
    INVALID_NOTE: "Gizleme notu zorunludur, en çok 500 karakter olabilir ve geçersiz karakter içermemelidir.",
    INVALID_REJECT_REASON: "Lütfen bir ret sebebi seçin.",
    FILTER_TERM_EXISTS: "Bu kelime zaten listede.",
    INVALID_FILTER_TERM: "Kelime geçersiz. En çok 100 karakterlik, harf içeren bir kelime yazın.",
};

function statusMessage(status: number): string {
    if (status === 400) return "Gönderilen bilgiler geçersiz. Lütfen kontrol edip tekrar deneyin.";
    if (status === 401) return "Oturumunuz sona erdi. Lütfen tekrar giriş yapın.";
    if (status === 403) return "Bu işlem için yetkiniz yok.";
    if (status === 404) return "Ürün ya da değerlendirme bulunamadı.";
    if (status === 409) return "İşlem şu anda yapılamıyor. Sayfayı yenileyip tekrar deneyin.";
    if (status === 429) return TEXTS.rateLimited;
    return "Bir sorun oluştu. Lütfen biraz sonra tekrar deneyin.";
}

/** Başarısız istek: `status` 0 ise sunucuya hiç ulaşılamadı (ağ hatası). */
export interface ApiFailure { ok: false; status: number; code: string | null; message: string }
export type ApiResult<T> = { ok: true; data: T } | ApiFailure;

/** Sunucunun hata gövdesinden kodu okur; metin her zaman bizim Türkçe tablomuzdan gelir (teknik metin sızmaz). */
async function failure(response: Response, messages: Record<string, string>): Promise<ApiFailure> {
    const body: Partial<ApiError> | null = await response.json().catch(() => null);
    const code = typeof body?.code === "string" ? body.code : null;
    return { ok: false, status: response.status, code, message: (code && messages[code]) || statusMessage(response.status) };
}

/**
 * İsteği atar, cevabı okur; ağ hatasında ve 2xx dışı cevapta ApiFailure döner (istisna atmaz).
 * Misafire açık sayfada (ürün detayı) oturum düşerse apiFetch yönlendirmez, SessionEndedError atar:
 * okuma isteğinde sayfa misafir olarak kalır; yazma isteğini (gönder, sil, oy) kullanıcı başlattığı için
 * giriş sayfasına gidilir, girişten sonra aynı ürünün değerlendirmelerine dönülür (?next=...#reviews).
 */
export async function request<T>(path: string, options: RequestInit = {}, messages: Record<string, string> = CODE_MESSAGES, returnHash = "reviews"): Promise<ApiResult<T>> {
    try {
        const response = await apiFetch(path, options);
        if (!response.ok) return await failure(response, messages);
        const data = response.status === 204 ? null : await response.json();
        return { ok: true, data: data as T };
    } catch (error) {
        if (error instanceof SessionEndedError) {
            if ((options.method ?? "GET").toUpperCase() !== "GET") window.location.href = loginPath(`${currentPath()}#${returnHash}`);
            return { ok: false, status: 401, code: null, message: statusMessage(401) };
        }
        return { ok: false, status: 0, code: null, message: TEXTS.network };
    }
}

// ---- Mağaza uçları ----

export const fetchSummary = (productId: number) => request<ReviewSummary>(`/api/products/${productId}/reviews/summary`);

export function fetchReviews(productId: number, sort: ReviewSort, star: number | null, cursor: string | null, topic: number | null = null) {
    const query = new URLSearchParams({ sort, size: String(REVIEW_PAGE_SIZE) });
    if (star) query.set("star", String(star));
    if (topic) query.set("topic", String(topic));
    if (cursor) query.set("cursor", cursor);
    return request<ReviewPage>(`/api/products/${productId}/reviews?${query}`);
}

/** Ürünün yayındaki yorumlarında geçen açık konular ve yorum sayıları (yapay zekâ atar, admin onaylar). */
export interface ReviewTopicCount { id: number; name: string; count: number }
export const fetchReviewTopics = (productId: number) => request<ReviewTopicCount[]>(`/api/products/${productId}/reviews/topics`);

/** URL'deki ?topic= değeri: pozitif tam sayı değilse süzgeç yok. */
export function parseTopic(value: string | null): number | null {
    const topic = Number(value);
    return Number.isSafeInteger(topic) && topic >= 1 ? topic : null;
}

export const fetchMyReviewState = (productId: number) => request<MyReviewState>(`/api/products/${productId}/reviews/me`);

export const createReview = (productId: number, body: ReviewRequest) =>
    request<OwnReview>(`/api/products/${productId}/reviews`, { method: "POST", body: JSON.stringify(body) });

export const updateReview = (reviewId: number, body: ReviewRequest) =>
    request<OwnReview>(`/api/reviews/${reviewId}`, { method: "PUT", body: JSON.stringify(body) });

export const deleteReview = (reviewId: number) => request<null>(`/api/reviews/${reviewId}`, { method: "DELETE" });

export const voteReview = (reviewId: number, helpful: boolean) =>
    request<VoteResponse>(`/api/reviews/${reviewId}/vote`, { method: helpful ? "PUT" : "DELETE" });

// ---- Biçimlendirme ----

/** Tek ondalık, virgüllü: 4.8 → "4,8". */
export const formatRating = (value: number): string =>
    value.toLocaleString("tr-TR", { minimumFractionDigits: 1, maximumFractionDigits: 1 });

/** "12 Kasım 2026" (Türkiye saatine göre). */
export const formatReviewDate = (value: string): string =>
    new Date(value).toLocaleDateString("tr-TR", { day: "numeric", month: "long", year: "numeric", timeZone: "Europe/Istanbul" });

/** "4,8 ★ · 166 Değerlendirme · 52 Yorum" ya da hiç puan yoksa "Henüz değerlendirme yok". */
export function summaryText(summary: ReviewSummary): string {
    if (!summary.ratingCount || summary.averageRating === null) return TEXTS.noRatings;
    return `${formatRating(summary.averageRating)} ★ · ${summary.ratingCount} Değerlendirme · ${summary.textCount} Yorum`;
}

/**
 * Sunucunun saklamadan önce sildiği görünmez karakterler (TextNormalizer.stripInvisible ile aynı küme):
 * yön işaretleri, sıfır genişlikli boşluk/birleştirmeyen, U+2060–2064, BOM, yumuşak tire, Arapça harf işareti,
 * Moğolca ünlü ayırıcı, etiket karakterleri ve ek düzlem varyasyon seçicileri. ZWJ (U+200D) emoji için kalır.
 */
const INVISIBLE = /[\u200B\u200C\u200E\u200F\u202A-\u202E\u2060-\u2064\u2066-\u2069\uFEFF\u00AD\u061C\u180E\u{E0000}-\u{E007F}]/gu;
/** Ek düzlem varyasyon seçicileri (U+E0100–E01EF); düzenli ifade sınıfında yazılamadığı için kod noktasıyla süzülür. */
const isSupplementarySelector = (character: string): boolean => {
    const code = character.codePointAt(0) ?? 0;
    return code >= 0xE0100 && code <= 0xE01EF;
};
/** Art arda varyasyon seçicilerinden (U+FE00–FE0F) yalnızca ilki kalır (sunucuyla aynı). */
const REPEATED_SELECTORS = /([\uFE00-\uFE0F])[\uFE00-\uFE0F]+/g;

/** Görünmez karakterleri sunucu gibi siler (TextNormalizer.stripInvisible). */
const stripInvisible = (text: string): string =>
    [...text.replace(INVISIBLE, "")].filter((character) => !isSupplementarySelector(character)).join("")
        .replace(REPEATED_SELECTORS, "$1");

/** Metni sunucunun saklayacağı hale getirir: görünmez karakterler silinir, baş/son boşluk (NBSP dahil) atılır. */
export const reviewTextForServer = (text: string): string => stripInvisible(text).trim();

/**
 * Sunucunun saydığı karakter sayısı: görünmez karakterler silindikten sonra kod noktası sayısı
 * (emoji gibi iki parçalı karakterler tek sayılır). Sayaç baş/son boşlukları da sayar; sınır denetimi
 * reviewTextForServer sonucuna yapılır.
 */
export const characterCount = (text: string): number => [...stripInvisible(text)].length;

export const STATUS_LABELS: Record<ReviewStatus, string> = {
    PUBLISHED: "Yayında",
    IN_REVIEW: "İncelemede",
    REJECTED: "Reddedildi",
    HIDDEN: "Admin gizledi",
    DELETED: "Kullanıcı sildi",
};

export const STATUS_BADGES: Record<ReviewStatus, string> = {
    PUBLISHED: "badge-green",
    IN_REVIEW: "badge-amber",
    REJECTED: "badge-red",
    HIDDEN: "badge-gray",
    DELETED: "badge-gray",
};

export const REJECT_REASON_LABELS: Record<RejectReason, string> = {
    LINK: "bağlantı içeriyor",
    CONTACT: "kişisel iletişim bilgisi içeriyor",
    INAPPROPRIATE: "uygunsuz ifade",
    FORMAT: "okunması zor biçim",
    OFF_PRODUCT: "ürünle ilgisiz",
};

/**
 * Ret sebebinin kısa metni. Sunucu kod (LINK…) gönderirse tablodan çevrilir; tanınmayan değer
 * gösterilmez (teknik metin sızmasın diye) ve null döner.
 */
export function rejectReasonLabel(value: string | null): string | null {
    if (!value) return null;
    return REJECT_REASON_LABELS[value as RejectReason] ?? null;
}

/** Misafirin "giriş yap" bağlantısı: girişten sonra aynı ürünün değerlendirmelerine döner (?next=). */
export const reviewLoginPath = (productId: number): string => loginPath(`/product/${productId}#reviews`);

// ---- Oturum (başka sekmede giriş/çıkış anında yansır) ----

function subscribeStorage(onChange: () => void): () => void {
    window.addEventListener("storage", onChange);
    return () => window.removeEventListener("storage", onChange);
}

/** Giriş yapılmış görünüyor mu; başka sekmede çıkış yapılınca kendiliğinden güncellenir. */
export const useLoggedIn = (): boolean => useSyncExternalStore(subscribeStorage, isLoggedIn);

/** Oturumdaki rol ("USER" | "ADMIN" | null). */
export const useRole = (): string | null => useSyncExternalStore(subscribeStorage, () => localStorage.getItem("role"));

// ---- Ürün özeti: başlıktaki satır ve değerlendirme bölümü aynı veriyi paylaşır ----
// Özet herkese açık veridir (kullanıcıya göre değişmez); bu yüzden modül düzeyinde tutulması kullanıcılar
// arasında bilgi taşımaz. Kullanıcıya özel /me durumu bileşen içinde (useMyReviewState) tutulur.

export type Loadable<T> = { status: "loading" } | { status: "error" } | { status: "ready"; data: T };

const LOADING: Loadable<never> = { status: "loading" };
const summaries = new Map<number, Loadable<ReviewSummary>>();
const summaryRequests = new Map<number, Promise<void>>();
/** Ürün başına son başlatılan özet isteğinin sırası: daha eski isteğin geç gelen cevabı yok sayılır. */
const summaryGenerations = new Map<number, number>();
const summaryListeners = new Set<() => void>();

function subscribeSummaries(onChange: () => void): () => void {
    summaryListeners.add(onChange);
    return () => summaryListeners.delete(onChange);
}

/**
 * Ürün özetini sunucudan yeniden okur ve dinleyen bileşenlere bildirir. `fresh` false iken (sayfa açılışı)
 * sürmekte olan istek paylaşılır. `fresh` true iken (yorum yazıldı/silindi) her zaman yeni istek atılır ve
 * ondan önce başlamış isteklerin cevabı uygulanmaz (eski sayılar yenisinin üstüne yazılmaz).
 * Önceki veri varsa istek sürerken o gösterilmeye devam eder.
 */
export function reloadSummary(productId: number, fresh = false): Promise<void> {
    const running = summaryRequests.get(productId);
    if (running && !fresh) return running;
    const generation = (summaryGenerations.get(productId) ?? 0) + 1;
    summaryGenerations.set(productId, generation);
    if (summaries.get(productId)?.status === "error") {
        summaries.set(productId, LOADING);
        summaryListeners.forEach((listener) => listener());
    }
    const pending: Promise<void> = fetchSummary(productId).then((result) => {
        if (summaryGenerations.get(productId) !== generation) return;
        summaries.set(productId, result.ok ? { status: "ready", data: result.data } : { status: "error" });
    }).finally(() => {
        if (summaryRequests.get(productId) === pending) summaryRequests.delete(productId);
        summaryListeners.forEach((listener) => listener());
    });
    summaryRequests.set(productId, pending);
    return pending;
}

/** Ürünün puan özeti; bileşen açılınca güncel hali sunucudan istenir. */
export function useReviewSummary(productId: number): Loadable<ReviewSummary> {
    const state = useSyncExternalStore(subscribeSummaries, () => summaries.get(productId) ?? LOADING);
    useEffect(() => { void reloadSummary(productId); }, [productId]);
    return state;
}

// ---- Kullanıcının yorumları (Siparişlerim bağlantıları) ----
// Liste, okunduğu andaki kullanıcı adıyla birlikte saklanır. Oturumdaki kullanıcı değişince (çıkış, başka
// kullanıcıyla giriş) eski liste hiç gösterilmez ve yeniden istenir; eski kullanıcının sürmekte olan
// isteğinin cevabı da yeni kullanıcıya yazılmaz.

const MINE_FRESH_MS = 10_000;
type MineState = Loadable<MyReviewRef[]> & { owner: string | null; at: number };
const MINE_EMPTY: MineState = { status: "loading", owner: null, at: 0 };
let mine: MineState = MINE_EMPTY;
let mineRequest: { owner: string | null; promise: Promise<void> } | null = null;
const mineListeners = new Set<() => void>();

const currentUser = (): string | null => localStorage.getItem("username");

function subscribeMine(onChange: () => void): () => void {
    mineListeners.add(onChange);
    return () => mineListeners.delete(onChange);
}

/** Oturumdaki kullanıcıya ait değilse liste "yükleniyor" sayılır. */
const mineSnapshot = (): MineState => (mine.owner === currentUser() ? mine : MINE_EMPTY);

/**
 * GET /api/reviews/mine; aynı kullanıcı için son 10 sn içinde okunduysa yeniden istenmez, aynı anda gelen
 * çağrılar tek isteği paylaşır.
 */
function ensureMine(): void {
    const owner = currentUser();
    if (mineRequest?.owner === owner) return;
    if (mine.owner === owner && mine.status === "ready" && Date.now() - mine.at < MINE_FRESH_MS) return;
    const promise = request<MyReviewRef[]>("/api/reviews/mine").then((result) => {
        if (currentUser() !== owner) return;
        mine = result.ok && Array.isArray(result.data)
            ? { status: "ready", data: result.data, owner, at: Date.now() }
            : { status: "error", owner, at: 0 };
    }).finally(() => {
        if (mineRequest?.promise === promise) mineRequest = null;
        mineListeners.forEach((listener) => listener());
    });
    mineRequest = { owner, promise };
}

/** Yorum yazılınca, düzenlenince ya da silinince Siparişlerim'deki bağlantılar yeniden okunsun. */
export function invalidateMyReviews(): void {
    mine = { ...mine, at: 0 };
}

/** Kullanıcının bu üründeki (silinmemiş) yorumu; liste yüklenmediyse "loading"/"error". */
export function useMyReviewFor(productId: number): Loadable<MyReviewRef | null> {
    const state = useSyncExternalStore(subscribeMine, mineSnapshot);
    useEffect(() => { ensureMine(); }, []);
    if (state.status !== "ready") return state;
    const found = state.data.find((item) => item.productId === productId && item.status !== "DELETED") ?? null;
    return { status: "ready", data: found };
}

// ---- Ürün sayfasında kullanıcının yazma hakkı ve kendi yorumu ----

/**
 * GET /reviews/me durumu. `enabled` false iken (misafir, yönetici) istek atılmaz.
 * Durum hangi ürün için okunduğuyla birlikte saklanır: ürün değişince yeni cevap gelene kadar
 * "loading" döner, önceki ürünün verisi asla "ready" olarak verilmez.
 * `reload` önceki veriyi göstermeye devam ederek yeniden okur; `retry` yükleniyor durumuna döner.
 */
export function useMyReviewState(productId: number, enabled: boolean) {
    const [stored, setStored] = useState<{ productId: number; value: Loadable<MyReviewState> }>({ productId, value: LOADING });
    const [version, setVersion] = useState(0);

    useEffect(() => {
        if (!enabled) return undefined;
        let active = true;
        void fetchMyReviewState(productId).then((result) => {
            if (active) setStored({ productId, value: result.ok ? { status: "ready", data: result.data } : { status: "error" } });
        });
        return () => { active = false; };
    }, [productId, enabled, version]);

    return {
        state: stored.productId === productId ? stored.value : LOADING,
        /** Sunucudan gelen yeni durumu hemen yansıtır (ör. kayıt cevabı). */
        set: (data: MyReviewState) => setStored({ productId, value: { status: "ready", data } }),
        reload: () => setVersion((current) => current + 1),
        retry: () => { setStored({ productId, value: LOADING }); setVersion((current) => current + 1); },
    };
}

export type MyReviewHandle = ReturnType<typeof useMyReviewState>;
