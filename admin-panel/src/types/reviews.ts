// Ürün yorumları API'sinin cevap biçimleri (sabit sözleşme: yorum-plan.md "Sabit API sözleşmesi" ve P8).
// Yönetici uçlarının gövdeleri backend'in kesinleşen DTO'larıyla (AdminReviewItem, FilterTermResponse,
// PendingCount) karşılaştırıldı.

import type { IsoInstant } from "./api";

export type ReviewSort = "newest" | "highest" | "lowest" | "helpful";

export type ReviewStatus = "PUBLISHED" | "IN_REVIEW" | "REJECTED" | "HIDDEN" | "DELETED";

/** Görünen isim seçeneği: tam isim, sansürlü ("B**** G**"), baş harfler ("B. G."). */
export type NameDisplay = "FULL" | "MASKED" | "INITIALS";

/** Admin reddinin sebebi. */
export type RejectReason = "LINK" | "CONTACT" | "INAPPROPRIATE" | "FORMAT" | "OFF_PRODUCT";

export type ReviewEligibility = "CAN_REVIEW" | "ALREADY_REVIEWED" | "NOT_PURCHASED" | "NOT_DELIVERED" | "ADMIN";

export interface AiSummary {
    text: string;
    basedOnReviewCount: number;
    generatedAt: IsoInstant;
}

/** GET /api/products/{id}/reviews/summary */
export interface ReviewSummary {
    ratingCount: number;
    textCount: number;
    averageRating: number | null;
    distribution: Record<"1" | "2" | "3" | "4" | "5", number>;
    aiSummary: AiSummary | null;
}

/** Mağazada görünen yorum. Kullanıcıya ait hiçbir alan (id, ad, e-posta) yoktur. */
export interface StoreReview {
    id: number;
    rating: number;
    text: string | null;
    displayName: string;
    createdAt: IsoInstant;
    edited: boolean;
    verifiedPurchase: boolean;
    helpfulCount: number;
    votedByMe: boolean;
    mine: boolean;
}

/** GET /api/products/{id}/reviews */
export interface ReviewPage {
    items: StoreReview[];
    nextCursor: string | null;
}

/** Kullanıcının kendi yorumu: durumu ve seçtiği isim biçimiyle. */
export interface OwnReview extends StoreReview {
    status: ReviewStatus;
    /** Yalnızca REJECTED iken ret sebebi kodu (LINK/CONTACT/INAPPROPRIATE/FORMAT); diğer durumlarda null. */
    statusReason: string | null;
    /** REJECTED iken bütün ret sebebi kodları (eski sunucu göndermez). */
    statusReasons?: string[];
    nameDisplay: NameDisplay;
}

/** GET /api/products/{id}/reviews/me */
export interface MyReviewState {
    eligibility: ReviewEligibility;
    /** Tek yorum kuralından kalma; sınırsız yorumda hep null. */
    review: OwnReview | null;
    /** Kullanıcının bu üründeki yorumları, yeni olan önce. */
    reviews: OwnReview[];
    nameOptions: { FULL: string | null; MASKED: string; INITIALS: string };
}

/** POST /api/products/{id}/reviews ve PUT /api/reviews/{id} gövdesi. */
export interface ReviewRequest {
    rating: number;
    text: string | null;
    nameDisplay: NameDisplay;
}

/** PUT|DELETE /api/reviews/{id}/vote */
export interface VoteResponse {
    helpfulCount: number;
    votedByMe: boolean;
}

/** GET /api/reviews/mine satırı. */
export interface MyReviewRef {
    productId: number;
    reviewId: number;
    status: ReviewStatus;
}

// ---- Yönetici (P8) ----

export interface AdminReviewUser {
    id: number;
    username: string;
    firstName: string | null;
    lastName: string | null;
    email: string | null;
}

export interface AdminReview {
    id: number;
    productId: number;
    productName: string;
    rating: number;
    text: string | null;
    displayName: string;
    /**
     * Sunucu her zaman gönderir. Arayüz kullanmadığı için isteğe bağlı tanımlı (eski test nesneleri derlensin).
     */
    nameDisplay?: NameDisplay;
    status: ReviewStatus;
    /** Filtrenin yakaladığı sebep kodları (PROFANITY, LINK, CONTACT, REPEATED_CHARS, ALL_CAPS, AI_OFFENSIVE). */
    filterReasons: string[];
    rejectReason: RejectReason | null;
    /** Bütün ret sebepleri; rejectReason ilkidir (eski sunucu göndermez). */
    rejectReasons?: RejectReason[];
    hideNote: string | null;
    createdAt: IsoInstant;
    editedAt: IsoInstant | null;
    /** Son moderasyon işleminin zamanı (sunucu her zaman gönderir; işlem yoksa null). */
    moderatedAt?: IsoInstant | null;
    /** Görülen sürüm; yayımla/reddet isteğine eklenir. */
    updatedAt: IsoInstant;
    helpfulCount: number;
    user: AdminReviewUser;
    /** Satın alma bugün hâlâ geçerli mi (sipariş iptal/iade edildiyse false). */
    purchaseValid: boolean;
}

export interface AdminReviewPage {
    items: AdminReview[];
    page: number;
    size: number;
    totalItems: number;
    totalPages: number;
}

/** WORD, PREFIX ve EXACT (Türkçe harfiyle tam kelime); başka tür gelirse "Diğer" gösterilir. */
export type FilterMatchType = "WORD" | "PREFIX" | "EXACT";

export interface ReviewFilterTerm {
    id: number;
    term: string;
    /** Filtrenin eşleştirdiği biçim (sunucu her zaman gönderir; arayüz kullanmıyor). */
    normalizedTerm?: string;
    matchType: FilterMatchType;
    active: boolean;
    /** Kesin küfür: eşleşen yorum yöneticiye sorulmadan reddedilir. */
    severe: boolean;
    createdAt: IsoInstant;
}
