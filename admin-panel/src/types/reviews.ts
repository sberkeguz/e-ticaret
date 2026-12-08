// Ürün yorumları API'sinin cevap biçimleri (sabit sözleşme: yorum-plan.md "Sabit API sözleşmesi" ve P8).
// Yönetici uçlarının gövdeleri backend'in kesinleşen DTO'larıyla (AdminReviewItem, FilterTermResponse,
// PendingCount) karşılaştırıldı.

import type { IsoInstant } from "./api";

export type ReviewSort = "newest" | "highest" | "lowest" | "helpful";

export type ReviewStatus = "PUBLISHED" | "IN_REVIEW" | "REJECTED" | "HIDDEN" | "DELETED";

/** Görünen isim seçeneği: tam isim, sansürlü ("B**** G**"), baş harfler ("B. G."). */
export type NameDisplay = "FULL" | "MASKED" | "INITIALS";

/** Admin reddinin sebebi. */
export type RejectReason = "LINK" | "CONTACT" | "INAPPROPRIATE" | "FORMAT";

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
    nameDisplay: NameDisplay;
}

/** GET /api/products/{id}/reviews/me */
export interface MyReviewState {
    eligibility: ReviewEligibility;
    review: OwnReview | null;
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

/** Sunucuda EXACT da var; arayüz yalnızca WORD ve PREFIX ekler, başka tür gelirse "Diğer" gösterir. */
export type FilterMatchType = "WORD" | "PREFIX";

export interface ReviewFilterTerm {
    id: number;
    term: string;
    /** Filtrenin eşleştirdiği biçim (sunucu her zaman gönderir; arayüz kullanmıyor). */
    normalizedTerm?: string;
    matchType: FilterMatchType;
    active: boolean;
    createdAt: IsoInstant;
}
