import type { Route } from "@playwright/test";
import type {
    AdminReview, AiSummary, MyReviewState, OwnReview, ReviewEligibility, ReviewFilterTerm, ReviewStatus, StoreReview,
} from "../src/types/reviews";
import type { MockAnswer } from "./mock-api";

/**
 * Ürün yorumları için sahte backend (mock-api.ts içinden çağrılır). Sözleşme: yorum-plan.md
 * "Sabit API sözleşmesi" ve P8. Durum bellekte tutulur; testler `ReviewMock` alanlarını değiştirerek
 * senaryo kurar, `requests` ile backend'e ne gittiğini denetler.
 */

/** Bellekteki yorum: mağaza alanları + sahibinin göreceği durum + yöneticinin göreceği kullanıcı. */
export interface MockReview extends OwnReview {
    productId: number;
    /** Yöneticinin göreceği gerçek kullanıcı. */
    user: AdminReview["user"];
    filterReasons: string[];
    hideNote: string | null;
    purchaseValid: boolean;
}

/** Sıradaki bir isteğe verilecek özel cevap: hazır, bağlantı kopması ya da test bırakana kadar bekleyen. */
export type PlannedAnswer = MockAnswer | "abort" | { gate: Promise<MockAnswer> };

export interface ReviewMock {
    reviews: MockReview[];
    /** Ürün başına yazma hakkı (yoksa NOT_PURCHASED). */
    eligibility: Record<number, ReviewEligibility>;
    nameOptions: MyReviewState["nameOptions"];
    /** Yeni ya da düzenlenen yorumun alacağı durum (filtre sonucu yerine). */
    nextStatus: ReviewStatus;
    nextStatusReason: string | null;
    /** "METOD /yol" anahtarıyla sıradaki özel cevaplar (ör. "GET /api/products/1/reviews/summary"). */
    planned: { key: string; answer: PlannedAnswer }[];
    /** Gelen yorum istekleri (sorgu ve gövdeleriyle). */
    requests: { method: string; path: string; query: string; body: unknown }[];
    filterTerms: ReviewFilterTerm[];
    nextId: number;
    /** Ürün başına yapay zekâ özeti (summary cevabındaki `aiSummary`; yoksa null). */
    aiSummaries: Record<number, AiSummary | null>;
    /** Ürün başına konu süzgeci (GET /api/products/{id}/reviews/topics; yoksa boş). */
    topics: Record<number, { id: number; name: string; count: number }[]>;
}

export const storeReview = (id: number, overrides: Partial<MockReview> = {}): MockReview => ({
    id, productId: 1, rating: 5, text: `Yorum ${id}: gayet güzel bir ürün.`, displayName: `M**** ${id}`,
    createdAt: `2026-11-${String(10 + (id % 18)).padStart(2, "0")}T09:00:00Z`, edited: false,
    verifiedPurchase: true, helpfulCount: 0, votedByMe: false, mine: false,
    status: "PUBLISHED", statusReason: null, nameDisplay: "MASKED",
    user: { id: 1000 + id, username: `kullanici${id}`, firstName: "Mehmet", lastName: `Kaya${id}`, email: `k${id}@example.com` },
    filterReasons: [], hideNote: null, purchaseValid: true,
    ...overrides,
});

export function newReviewMock(overrides: Partial<ReviewMock> = {}): ReviewMock {
    return {
        reviews: [],
        eligibility: {},
        nameOptions: { FULL: "Ayşe Yılmaz", MASKED: "A*** Y*****", INITIALS: "A. Y." },
        nextStatus: "PUBLISHED",
        nextStatusReason: null,
        planned: [],
        requests: [],
        filterTerms: [],
        nextId: 500,
        aiSummaries: {},
        topics: {},
        ...overrides,
    };
}

const json = (route: Route, body: unknown, status = 200) =>
    route.fulfill({ status, contentType: "application/json", body: JSON.stringify(body) });

const error = (route: Route, status: number, code: string, message: string) => json(route, { status, code, message }, status);

const toStore = (review: MockReview): StoreReview => ({
    id: review.id, rating: review.rating, text: review.text, displayName: review.displayName, createdAt: review.createdAt,
    edited: review.edited, verifiedPurchase: review.verifiedPurchase, helpfulCount: review.helpfulCount,
    votedByMe: review.votedByMe, mine: review.mine,
});

const toOwn = (review: MockReview): OwnReview => ({
    ...toStore(review), status: review.status, statusReason: review.statusReason, statusReasons: review.statusReasons, nameDisplay: review.nameDisplay,
});

const toAdmin = (review: MockReview): AdminReview => ({
    id: review.id, productId: review.productId, productName: `Ürün ${review.productId}`, rating: review.rating,
    text: review.text, displayName: review.displayName, status: review.status, filterReasons: review.filterReasons,
    rejectReason: review.status === "REJECTED" ? (review.statusReason as AdminReview["rejectReason"]) : null,
    rejectReasons: review.status === "REJECTED" ? ((review.statusReasons ?? (review.statusReason ? [review.statusReason] : [])) as AdminReview["rejectReasons"]) : [],
    hideNote: review.hideNote, createdAt: review.createdAt, editedAt: review.edited ? "2026-11-30T09:00:00Z" : null,
    updatedAt: "2026-11-30T09:00:00.123456Z",
    helpfulCount: review.helpfulCount, user: review.user, purchaseValid: review.purchaseValid,
});

const published = (mock: ReviewMock, productId: number) =>
    mock.reviews.filter((review) => review.productId === productId && review.status === "PUBLISHED");

const mineFor = (mock: ReviewMock, productId: number) =>
    mock.reviews.find((review) => review.productId === productId && review.mine && review.status !== "DELETED");

/** Eşitlikte yeni olan önce gelir (sonra id). */
const newestFirst = (a: MockReview, b: MockReview) => b.createdAt.localeCompare(a.createdAt) || b.id - a.id;

const SORTS: Record<string, (a: MockReview, b: MockReview) => number> = {
    newest: newestFirst,
    highest: (a, b) => b.rating - a.rating || newestFirst(a, b),
    lowest: (a, b) => a.rating - b.rating || newestFirst(a, b),
    helpful: (a, b) => b.helpfulCount - a.helpfulCount || newestFirst(a, b),
};

async function sendPlanned(route: Route, planned: PlannedAnswer) {
    if (planned === "abort") return route.abort("failed");
    const answer = "gate" in planned ? await planned.gate : planned;
    return typeof answer.body === "string"
        ? route.fulfill({ status: answer.status, contentType: "text/html", body: answer.body })
        : json(route, answer.body, answer.status);
}

interface ReviewRequest { method: string; path: string; url: URL; body: Record<string, unknown>; role: string }

/** Yorum uçlarından biriyse cevaplar ve true döner; değilse false (mock-api devam eder). */
export async function handleReviewRoute(route: Route, mock: ReviewMock, { method, path, url, body, role }: ReviewRequest): Promise<boolean> {
    const isReviewPath = /^\/api\/products\/\d+\/reviews/.test(path) || path.startsWith("/api/reviews")
        || path.startsWith("/api/admin/reviews") || path.startsWith("/api/admin/review-filter-terms");
    if (!isReviewPath) return false;

    mock.requests.push({ method, path, query: url.search, body: route.request().postData() ? body : null });
    const plannedIndex = mock.planned.findIndex((item) => item.key === `${method} ${path}`);
    if (plannedIndex >= 0) {
        const [planned] = mock.planned.splice(plannedIndex, 1);
        await sendPlanned(route, planned!.answer);
        return true;
    }

    let match: RegExpMatchArray | null;
    if ((match = path.match(/^\/api\/products\/(\d+)\/reviews\/summary$/)) && method === "GET") {
        const items = published(mock, Number(match[1]));
        const distribution = { 1: 0, 2: 0, 3: 0, 4: 0, 5: 0 } as Record<string, number>;
        items.forEach((review) => { distribution[review.rating] = (distribution[review.rating] ?? 0) + 1; });
        const sum = items.reduce((total, review) => total + review.rating, 0);
        await json(route, {
            ratingCount: items.length,
            textCount: items.filter((review) => review.text).length,
            averageRating: items.length ? Math.round((sum / items.length) * 10) / 10 : null,
            distribution,
            aiSummary: mock.aiSummaries[Number(match[1])] ?? null,
        });
        return true;
    }
    if ((match = path.match(/^\/api\/products\/(\d+)\/reviews$/)) && method === "GET") {
        const star = Number(url.searchParams.get("star") ?? 0);
        const sort = SORTS[url.searchParams.get("sort") ?? "newest"] ?? newestFirst;
        const size = Number(url.searchParams.get("size") ?? 10);
        const offset = Number((url.searchParams.get("cursor") ?? "c0").slice(1));
        const found = published(mock, Number(match[1]))
            .filter((review) => review.text && (!star || review.rating === star))
            .sort(sort);
        const items = found.slice(offset, offset + size);
        await json(route, { items: items.map(toStore), nextCursor: offset + size < found.length ? `c${offset + size}` : null });
        return true;
    }
    if ((match = path.match(/^\/api\/products\/(\d+)\/reviews\/topics$/)) && method === "GET") {
        await json(route, mock.topics[Number(match[1])] ?? []);
        return true;
    }
    if ((match = path.match(/^\/api\/products\/(\d+)\/reviews\/me$/)) && method === "GET") {
        const productId = Number(match[1]);
        const own = mineFor(mock, productId);
        const eligibility: ReviewEligibility = role === "ADMIN" ? "ADMIN"
            : own ? "ALREADY_REVIEWED" : mock.eligibility[productId] ?? "NOT_PURCHASED";
        await json(route, { eligibility, review: own ? toOwn(own) : null, nameOptions: mock.nameOptions });
        return true;
    }
    if ((match = path.match(/^\/api\/products\/(\d+)\/reviews$/)) && method === "POST") {
        const productId = Number(match[1]);
        if (role === "ADMIN") { await error(route, 403, "ADMIN_CANNOT_REVIEW", "Yönetici değerlendirme yazamaz."); return true; }
        if (mineFor(mock, productId)) {
            await error(route, 409, "REVIEW_ALREADY_EXISTS", "Bu ürünü zaten değerlendirdiniz. Mevcut değerlendirmenizi düzenleyebilirsiniz.");
            return true;
        }
        if ((mock.eligibility[productId] ?? "NOT_PURCHASED") !== "CAN_REVIEW") {
            await error(route, 403, "REVIEW_NOT_ELIGIBLE", "Yalnızca bu ürünü satın alıp teslim alan müşteriler değerlendirme yapabilir.");
            return true;
        }
        const nameDisplay = body.nameDisplay as MockReview["nameDisplay"];
        const created = storeReview(mock.nextId++, {
            productId, rating: Number(body.rating), text: (body.text as string | null) ?? null,
            displayName: mock.nameOptions[nameDisplay] ?? mock.nameOptions.MASKED, nameDisplay,
            createdAt: "2026-12-01T09:00:00Z", mine: true, helpfulCount: 0,
            status: mock.nextStatus, statusReason: mock.nextStatusReason,
        });
        mock.reviews.push(created);
        await json(route, toOwn(created), 201);
        return true;
    }
    if ((match = path.match(/^\/api\/reviews\/(\d+)$/)) && (method === "PUT" || method === "DELETE")) {
        const review = mock.reviews.find((item) => item.id === Number(match![1]) && item.status !== "DELETED");
        if (!review) { await error(route, 404, "RESOURCE_NOT_FOUND", "Değerlendirme bulunamadı."); return true; }
        if (!review.mine) { await error(route, 403, "REVIEW_FORBIDDEN", "Bu değerlendirme size ait değil."); return true; }
        if (method === "DELETE") {
            review.status = "DELETED";
            await route.fulfill({ status: 204 });
            return true;
        }
        if (review.status === "HIDDEN") {
            await error(route, 409, "REVIEW_HIDDEN_BY_ADMIN", "Bu değerlendirme yönetici tarafından yayından kaldırıldı.");
            return true;
        }
        const nameDisplay = body.nameDisplay as MockReview["nameDisplay"];
        Object.assign(review, {
            rating: Number(body.rating), text: (body.text as string | null) ?? null, nameDisplay,
            displayName: mock.nameOptions[nameDisplay] ?? mock.nameOptions.MASKED, edited: true,
            status: mock.nextStatus, statusReason: mock.nextStatusReason,
        });
        await json(route, toOwn(review));
        return true;
    }
    if ((match = path.match(/^\/api\/reviews\/(\d+)\/vote$/)) && (method === "PUT" || method === "DELETE")) {
        const review = mock.reviews.find((item) => item.id === Number(match![1]) && item.status === "PUBLISHED");
        if (!review) { await error(route, 404, "RESOURCE_NOT_FOUND", "Değerlendirme bulunamadı."); return true; }
        if (review.mine) { await error(route, 403, "CANNOT_VOTE_OWN", "Kendi değerlendirmenize oy veremezsiniz."); return true; }
        const vote = method === "PUT";
        if (vote !== review.votedByMe) review.helpfulCount += vote ? 1 : -1;
        review.votedByMe = vote;
        await json(route, { helpfulCount: review.helpfulCount, votedByMe: review.votedByMe });
        return true;
    }
    if (path === "/api/reviews/mine" && method === "GET") {
        await json(route, mock.reviews
            .filter((review) => review.mine && review.status !== "DELETED")
            .map((review) => ({ productId: review.productId, reviewId: review.id, status: review.status })));
        return true;
    }

    // ---- Yönetici ----
    if (path === "/api/admin/reviews/pending-count" && method === "GET") {
        await json(route, { count: mock.reviews.filter((review) => review.status === "IN_REVIEW").length });
        return true;
    }
    if (path === "/api/admin/reviews" && method === "GET") {
        const query = url.searchParams;
        const page = Number(query.get("page") ?? 0);
        const size = Number(query.get("size") ?? 20);
        const found = mock.reviews
            .filter((review) => !query.get("status") || review.status === query.get("status"))
            .filter((review) => !query.get("productId") || review.productId === Number(query.get("productId")))
            .filter((review) => !query.get("rating") || review.rating === Number(query.get("rating")))
            .filter((review) => !query.get("from") || review.createdAt.slice(0, 10) >= (query.get("from") as string))
            .filter((review) => !query.get("to") || review.createdAt.slice(0, 10) <= (query.get("to") as string))
            .sort(newestFirst);
        await json(route, {
            items: found.slice(page * size, (page + 1) * size).map(toAdmin), page, size,
            totalItems: found.length, totalPages: Math.ceil(found.length / size),
        });
        return true;
    }
    if ((match = path.match(/^\/api\/admin\/reviews\/(\d+)\/(hide|restore|publish|reject)$/)) && method === "POST") {
        const review = mock.reviews.find((item) => item.id === Number(match![1]));
        const action = match[2] as string;
        const from: Record<string, ReviewStatus> = { hide: "PUBLISHED", restore: "HIDDEN", publish: "IN_REVIEW", reject: "IN_REVIEW" };
        const to: Record<string, ReviewStatus> = { hide: "HIDDEN", restore: "PUBLISHED", publish: "PUBLISHED", reject: "REJECTED" };
        if (!review) { await error(route, 404, "RESOURCE_NOT_FOUND", "Değerlendirme bulunamadı."); return true; }
        const allowed = action === "publish" && review.status === "REJECTED";
        if (review.status !== from[action] && !allowed) {
            await error(route, 409, "REVIEW_INVALID_TRANSITION", "Değerlendirmenin durumu bu işleme uygun değil.");
            return true;
        }
        review.status = to[action] as ReviewStatus;
        if (action === "publish") { review.statusReason = null; review.statusReasons = []; }
        if (action === "hide") review.hideNote = String(body.note ?? "");
        if (action === "reject") {
            const codes = Array.isArray(body.reasons) ? body.reasons.map(String) : [String(body.reason)];
            review.statusReason = codes[0] ?? null;
            review.statusReasons = codes;
        }
        await json(route, toAdmin(review));
        return true;
    }
    if (path === "/api/admin/review-filter-terms" && method === "GET") {
        await json(route, mock.filterTerms);
        return true;
    }
    if (path === "/api/admin/review-filter-terms" && method === "POST") {
        const term: ReviewFilterTerm = {
            id: mock.nextId++, term: String(body.term), matchType: body.matchType as ReviewFilterTerm["matchType"],
            active: true, severe: body.severe === true, createdAt: "2026-12-01T09:00:00Z",
        };
        mock.filterTerms.push(term);
        await json(route, term, 201);
        return true;
    }
    if ((match = path.match(/^\/api\/admin\/review-filter-terms\/(\d+)$/)) && method === "PATCH") {
        const term = mock.filterTerms.find((item) => item.id === Number(match![1]));
        if (!term) { await json(route, { code: "FILTER_TERM_NOT_FOUND", message: "Kelime bulunamadı." }, 404); return true; }
        term.severe = body.severe === true;
        await json(route, term);
        return true;
    }
    if ((match = path.match(/^\/api\/admin\/review-filter-terms\/(\d+)$/)) && method === "DELETE") {
        mock.filterTerms = mock.filterTerms.filter((term) => term.id !== Number(match![1]));
        await route.fulfill({ status: 204 });
        return true;
    }
    return false;
}
