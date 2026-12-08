import type { Route } from "@playwright/test";
import type { OrderResponse } from "../src/types/api";
import type { OrderReturns, ReturnRequestView, ReturnStatus } from "../src/types/returns";

/**
 * İade talepleri için sahte backend (mock-api.ts içinden çağrılır). Gerçeği: returns/ReturnController.
 * Sipariş kalemi numarası sahte: sipariş no × 100 + sıra (1'den).
 */
export interface ReturnsMock {
    requests: ReturnRequestView[];
    /** Teslim edilmiş siparişte bile talep açılamasın (ör. 14 gün geçti); sebep metni. */
    blocked: Record<number, string>;
    /** Gelen POST istekleri (yol ve gövde). */
    posts: { path: string; body: unknown }[];
    nextId: number;
}

export const newReturnsMock = (overrides: Partial<ReturnsMock> = {}): ReturnsMock => ({
    requests: [], blocked: {}, posts: [], nextId: 1, ...overrides,
});

export const orderItemId = (orderId: number, index: number): number => orderId * 100 + index + 1;

const json = (route: Route, body: unknown, status = 200) =>
    route.fulfill({ status, contentType: "application/json", body: JSON.stringify(body) });

const notFound = (route: Route) => json(route, { status: 404, code: "RESOURCE_NOT_FOUND", message: "Sipariş bulunamadı." }, 404);

function view(mock: ReturnsMock, found: OrderResponse): OrderReturns {
    const requests = mock.requests.filter((item) => item.orderId === found.id);
    const items = found.items.map((line, index) => {
        const id = orderItemId(found.id, index);
        const reserved = requests.filter((item) => item.status !== "REJECTED")
            .flatMap((item) => item.items).filter((item) => item.orderItemId === id)
            .reduce((sum, item) => sum + item.quantity, 0);
        return {
            orderItemId: id, productId: line.productId, productName: line.productName, price: line.price,
            quantity: line.quantity, returnableQuantity: Math.max(0, line.quantity - reserved),
        };
    });
    const delivered = found.status === "DELIVERED";
    const left = items.some((item) => item.returnableQuantity > 0);
    const blockedReason = !delivered ? "Sipariş teslim edilmeden iade talebi açılamaz."
        : mock.blocked[found.id] ?? (left ? null : "Bu siparişteki tüm ürünler için iade talebi açılmış.");
    return {
        canRequest: blockedReason === null, blockedReason,
        deliveredAt: delivered ? "2026-12-01T10:00:00Z" : null,
        deadline: delivered ? "2026-12-15T10:00:00Z" : null,
        items, requests,
    };
}

/**
 * İade uçlarını karşılar; iade isteği değilse false döner. `orderFor` erişimi denetler (yoksa 404):
 * hesaplı yolda sipariş listesi, misafir yolunda takip anahtarı.
 */
export async function handleReturnRoute(
    route: Route, mock: ReturnsMock,
    req: { method: string; path: string; url: URL; body: Record<string, unknown> },
    orderFor: (orderId: number, guest: boolean) => OrderResponse | undefined,
): Promise<boolean> {
    const { method, path, url, body } = req;
    let match: RegExpMatchArray | null;

    if ((match = path.match(/^\/api\/(guest\/)?orders\/(\d+)\/returns$/))) {
        const found = orderFor(Number(match[2]), Boolean(match[1]));
        if (!found) { await notFound(route); return true; }
        const current = view(mock, found);
        if (method === "GET") { await json(route, current); return true; }
        mock.posts.push({ path, body });
        if (!current.canRequest) {
            await json(route, { status: 409, code: "RETURN_NOT_ALLOWED", message: current.blockedReason }, 409);
            return true;
        }
        const chosen = (body.items as { orderItemId: number; quantity: number }[]).map((line) => {
            const item = current.items.find((candidate) => candidate.orderItemId === line.orderItemId)!;
            return { orderItemId: item.orderItemId, productId: item.productId, productName: item.productName, price: item.price, quantity: line.quantity };
        });
        const created: ReturnRequestView = {
            id: mock.nextId++, orderId: found.id, status: "REQUESTED", reason: String(body.reason),
            amount: chosen.reduce((sum, item) => sum + Number(item.price) * item.quantity, 0),
            adminNote: null, createdAt: "2026-12-05T10:00:00Z", decidedAt: null, refundedAt: null, items: chosen,
        };
        mock.requests.push(created);
        await json(route, created, 201);
        return true;
    }

    if (path === "/api/admin/returns/pending-count" && method === "GET") {
        await json(route, { count: mock.requests.filter((item) => item.status === "REQUESTED").length });
        return true;
    }
    if (path === "/api/admin/returns" && method === "GET") {
        const status = url.searchParams.get("status") ?? "REQUESTED";
        const page = Number(url.searchParams.get("page") ?? 0);
        const size = Number(url.searchParams.get("size") ?? 20);
        const found = mock.requests.filter((item) => status === "ALL" || item.status === status)
            .sort((a, b) => b.id - a.id);
        await json(route, { items: found.slice(page * size, (page + 1) * size), total: found.length });
        return true;
    }
    if ((match = path.match(/^\/api\/admin\/returns\/(\d+)$/)) && method === "POST") {
        mock.posts.push({ path, body });
        const index = mock.requests.findIndex((item) => item.id === Number(match![1]));
        const current = mock.requests[index];
        if (!current) {
            await json(route, { status: 404, code: "RETURN_NOT_FOUND", message: "İade talebi bulunamadı." }, 404);
            return true;
        }
        const next: Record<string, [ReturnStatus, ReturnStatus]> = {
            APPROVE: ["REQUESTED", "APPROVED"], REJECT: ["REQUESTED", "REJECTED"], REFUNDED: ["APPROVED", "REFUNDED"],
        };
        const step = next[String(body.action)];
        if (!step || current.status !== step[0]) {
            await json(route, { status: 409, code: "RETURN_STATE", message: "Bu talebin durumu değişmiş." }, 409);
            return true;
        }
        const note = typeof body.note === "string" && body.note ? body.note : current.adminNote;
        mock.requests[index] = {
            ...current, status: step[1], adminNote: note,
            decidedAt: step[1] === "REFUNDED" ? current.decidedAt : "2026-12-06T10:00:00Z",
            refundedAt: step[1] === "REFUNDED" ? "2026-12-07T10:00:00Z" : null,
        };
        await json(route, mock.requests[index]);
        return true;
    }
    return false;
}
