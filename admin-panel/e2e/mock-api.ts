import type { Page, Route } from "@playwright/test";
import type {
    AdminOrderResponse, CartItemResponse, OrderResponse, OrderStatus, PaymentResult, ProductResponse, ProfileResponse, Role,
} from "../src/types/api";
import { handleReviewRoute, newReviewMock, type ReviewMock } from "./mock-reviews";
import { handleReturnRoute, newReturnsMock, type ReturnsMock } from "./mock-returns";
import { handleQuestionRoute, newQuestionsMock, type QuestionsMock } from "./mock-questions";
import { handleProductTypeRoute, newProductTypesMock, type ProductTypesMock } from "./mock-product-types";

/** Sahte backend'in vereceği tek cevap. `body` metinse JSON olmayan (HTML) cevap gider. */
export interface MockAnswer { status: number; body: unknown }

/**
 * Kargo isteğine verilecek cevap: hazır cevap, bağlantı kopması ("abort"), hiç cevap vermeme
 * ("hang") ya da test serbest bırakana kadar bekleyen cevap (gate).
 */
export type ShipmentAnswer = MockAnswer | "abort" | "hang" | { gate: Promise<MockAnswer> };

/**
 * Testler için sahte backend. Gerçek API'nin cevap biçimlerini (src/types/api.ts) kullanır ve
 * durumu bellekte tutar: sepet, siparişler, ödeme sonucu, "2D ödeme alınabilir mi".
 * Tanınmayan istek 404 döner ve `unknown` listesine yazılır (test sonunda boş olmalı).
 */
export interface MockState {
    username: string;
    role: Role;
    products: ProductResponse[];
    cart: { productId: number; quantity: number }[];
    orders: OrderResponse[];
    profile: ProfileResponse;
    /** GET /api/payments/availability cevabı (RabbitMQ çalışıyor mu). */
    paymentsAvailable: boolean;
    /** Sıradaki ödeme durum sorularının cevapları; boşsa "processing". */
    statusAnswers: { result: PaymentResult; message?: string | null }[];
    /** Backend'e gelen ödeme istekleri (gövdeleriyle). */
    payments: { path: string; body: Record<string, unknown> }[];
    cancelled: number[];
    /** Yönetici sipariş listesi (GET /api/admin/orders); kargo testleri bozuk veriyi de buraya koyar. */
    adminOrders: AdminOrderResponse[];
    /** GET /api/admin/orders isteği sayısı (liste yeniden yüklendi mi). */
    listRequests: number;
    /** Gelen kargo istekleri (kargoya ver / tekrar dene), gövdeleriyle (gövde yoksa null). */
    shipmentRequests: { path: string; body: unknown }[];
    /** Sıradaki kargo isteklerinin cevapları; boşsa istek başarılı sayılır ve gönderi REQUESTED olur. */
    shipmentAnswers: ShipmentAnswer[];
    /**
     * Sıradaki PATCH .../status cevapları (hazır ya da test serbest bırakana kadar bekleyen);
     * boşsa durum değişir ve sipariş döner.
     */
    statusPatchAnswers: (MockAnswer | { gate: Promise<MockAnswer> })[];
    /** Gelen durum değiştirme istekleri. */
    statusPatches: { id: number; status: OrderStatus }[];
    /** Ürün yorumları (e2e/mock-reviews.ts). */
    reviews: ReviewMock;
    /** İade talepleri (e2e/mock-returns.ts). */
    returns: ReturnsMock;
    /** Soru-cevap (e2e/mock-questions.ts). */
    questions: QuestionsMock;
    /** Ürün türleri (e2e/mock-product-types.ts). */
    productTypes: ProductTypesMock;
    /** Misafir: tarayıcıda oturum yok, yenileme reddedilir; POST /api/auth/login oturumu açar. */
    guest: boolean;
    /** Oturum düşmüş: tarayıcı girişli sanır ama yenileme reddedilir (yeniden giriş gerekir). */
    refreshFails: boolean;
    /**
     * Erişim token'ının süresi dolmuş: token'lı istek (auth uçları hariç) 401 TOKEN_INVALID alır,
     * başarılı yenileme bunu kapatır (gerçek backend'deki JwtAuthFilter gibi).
     */
    tokenExpired: boolean;
    /** Misafirken Authorization başlığıyla gelen istekler (boş olmalı). */
    guestRequestsWithToken: string[];
    /** POST /api/auth/register gövdeleri. */
    registrations: { username: string }[];
    /** Misafir siparişlerinin gizli takip anahtarları (sipariş numarası → anahtar). */
    guestTokens: Record<number, string>;
    /** GET /api/admin/products sorgu metinleri (sayfa, arama, stok). */
    adminProductRequests: string[];
    unknown: string[];
}

export const product = (id: number, name: string, price: number, stock = 10): ProductResponse => ({
    id, name, price, stock, description: `${name} açıklaması`, imageUrl: null, origin: null,
    brandId: null, brandName: null, categoryIds: [], categoryNames: [], testProduct: false,
});

export const order = (id: number, overrides: Partial<OrderResponse> = {}): OrderResponse => ({
    id, username: "musteri", firstName: "Ayşe", lastName: "Yılmaz", phone: "0555 123 45 67",
    city: "İstanbul", district: "Kadıköy", neighborhood: "Moda", address: "Test sok. 1",
    total: 20, status: "PAYMENT_PENDING", createdAt: "2026-11-18T10:00:00Z",
    items: [{ productId: 1, productName: "Elma", price: 10, quantity: 2 }],
    paymentProcessing: false,
    ...overrides,
});

/** Yönetici listesindeki sipariş: hazırlanıyor, gönderisiz, kargoya verilemez (testler değiştirir). */
export const adminOrder = (id: number, overrides: Partial<AdminOrderResponse> = {}): AdminOrderResponse => ({
    ...order(id, { status: "PREPARING" }), canShip: false, shipment: null, ...overrides,
});

/**
 * Sayfadaki konsol hata/uyarılarını ve yakalanmamış hataları toplar (test sonunda boş olmalı).
 * Tarayıcının kendi ağ satırları ("Failed to load resource: ... 409") uygulama kodu değildir, sayılmaz.
 */
export function trackConsoleErrors(page: Page): string[] {
    const errors: string[] = [];
    page.on("console", (message) => {
        if (message.type() !== "error" && message.type() !== "warning") return;
        if (message.text().startsWith("Failed to load resource")) return;
        errors.push(`${message.type()}: ${message.text()}`);
    });
    page.on("pageerror", (error) => errors.push(`pageerror: ${error.message}`));
    return errors;
}

export function newState(overrides: Partial<MockState> = {}): MockState {
    return {
        username: "musteri",
        role: "USER",
        products: [product(1, "Elma", 10), product(2, "Armut", 15)],
        cart: [],
        orders: [],
        profile: {
            username: "musteri", role: "USER", firstName: "Ayşe", lastName: "Yılmaz", phone: "0555 123 45 67",
            email: "ayse@example.com", identityNumber: "11111111110", city: "İstanbul", district: "Kadıköy",
            neighborhood: "Moda", address: "Test sok. 1",
        },
        paymentsAvailable: true,
        statusAnswers: [],
        payments: [],
        cancelled: [],
        adminOrders: [],
        listRequests: 0,
        shipmentRequests: [],
        shipmentAnswers: [],
        statusPatchAnswers: [],
        statusPatches: [],
        reviews: newReviewMock(),
        returns: newReturnsMock(),
        questions: newQuestionsMock(),
        productTypes: newProductTypesMock(),
        guest: false,
        refreshFails: false,
        tokenExpired: false,
        guestRequestsWithToken: [],
        registrations: [],
        guestTokens: {},
        adminProductRequests: [],
        unknown: [],
        ...overrides,
    };
}

const json = (route: Route, body: unknown, status = 200, headers: Record<string, string> = {}) =>
    route.fulfill({ status, contentType: "application/json", headers, body: JSON.stringify(body) });

/** Hazır cevabı gönderir: gövde metinse HTML olarak (ör. JSON olmayan 404). */
const answer = (route: Route, { status, body }: MockAnswer) => (typeof body === "string"
    ? route.fulfill({ status, contentType: "text/html", body })
    : json(route, body, status));

/** Arama: kullanıcı adı, alıcı adı, telefon ya da ürün adında geçen (büyük/küçük harf duyarsız). */
const matchesQuery = (item: AdminOrderResponse, query: string): boolean => {
    if (!query) return true;
    const needle = query.toLocaleLowerCase("tr-TR");
    return [item.username, item.firstName, item.lastName, item.phone, ...item.items.map((line) => line.productName)]
        .some((text) => String(text).toLocaleLowerCase("tr-TR").includes(needle));
};

/** Kargo isteği başarılı: gönderi REQUESTED olur (tekrar denemede istek numarası bir artar). */
function requestShipment(state: MockState, id: number): AdminOrderResponse | undefined {
    const index = state.adminOrders.findIndex((item) => item.id === id);
    const current = state.adminOrders[index];
    if (!current) return undefined;
    const updated: AdminOrderResponse = {
        ...current,
        canShip: false,
        shipment: {
            status: "REQUESTED", carrierName: null, trackingNumber: null, trackingUrl: null,
            statusAt: "2026-11-23T10:00:00Z", requestNo: (current.shipment?.requestNo ?? 0) + 1,
            failureReason: null, canRetry: false,
        },
    };
    state.adminOrders[index] = updated;
    return updated;
}

const cartResponse = (state: MockState): CartItemResponse[] => state.cart.flatMap((line) => {
    const item = state.products.find((candidate) => candidate.id === line.productId);
    return item ? [{ productId: item.id, name: item.name, price: item.price, imageUrl: null, stock: item.stock, quantity: line.quantity }] : [];
});

/**
 * Gerçek backend'deki gibi (SecurityConfig) herkese açık uçlar: giriş/kayıt, kategori/marka listesi,
 * ürün okuma (GET) ve ürün yorumlarının listesi/özeti (GET). Geri kalan her şey Authorization başlığı
 * ister; yoksa kodsuz 403 döner.
 */
const isPublic = (method: string, path: string): boolean => path.startsWith("/api/auth/")
    || path.startsWith("/api/user/")
    || (method === "GET" && /^\/api\/products(\/search|\/\d+)?$/.test(path))
    || (method === "GET" && /^\/api\/products\/\d+\/reviews(\/summary)?$/.test(path))
    || ((method === "GET" || method === "POST") && /^\/api\/products\/\d+\/questions$/.test(path))
    || (method === "GET" && /^\/api\/products\/\d+\/questions\/topics$/.test(path))
    || path.startsWith("/api/guest/")
    || (method === "GET" && path === "/api/payments/availability");

/** Sipariş detayı (GET .../details): teslim edilmişse ödenmiş sayılır. */
const orderDetail = (found: OrderResponse) => {
    const paid = found.status !== "PAYMENT_PENDING" && found.status !== "CANCELLED";
    return {
        id: found.id, createdAt: found.createdAt, orderStatus: found.status, paymentStatus: paid ? "PAID" : "PENDING",
        total: found.total, paidAmount: paid ? found.total : 0,
        firstName: found.firstName, lastName: found.lastName, phone: found.phone, city: found.city,
        district: found.district, neighborhood: found.neighborhood, address: found.address,
        items: found.items.map((item) => ({ ...item, brand: null, lineTotal: item.price * item.quantity })),
    };
};

/** Misafir siparişinin sahte takip anahtarı (gerçeği gibi 43 karakter, URL'de güvenli). */
export const guestToken = (orderId: number): string => `t${orderId}`.padEnd(43, "x");

/**
 * Oturum açık başlar (yenileme çereziyle token alınır) ve tüm /api istekleri sahte backend'e gider.
 * state.guest ise oturumsuz (misafir) başlar.
 */
export async function mockBackend(page: Page, state: MockState): Promise<MockState> {
    await page.addInitScript(({ username, role, guest }) => {
        if (!sessionStorage.getItem("e2e-started")) {
            sessionStorage.setItem("e2e-started", "1");
            localStorage.clear();
            if (guest) return;
            localStorage.setItem("username", username);
            localStorage.setItem("role", role);
        }
    }, { username: state.username, role: state.role, guest: state.guest });

    // Türkiye il/ilçe/mahalle listesi (dış servis).
    await page.route("https://api.turkiyeapi.dev/**", (route) => {
        const url = route.request().url();
        if (url.includes("/provinces")) return json(route, { data: [{ id: 34, name: "İstanbul" }, { id: 6, name: "Ankara" }] });
        if (url.includes("/districts")) return json(route, { data: [{ id: 1, name: "Kadıköy" }] });
        return json(route, { data: [{ id: 1, name: "Moda" }] });
    });

    await page.route((url) => url.pathname.startsWith("/api/"), async (route) => {
        const request = route.request();
        const url = new URL(request.url());
        const path = url.pathname;
        const method = request.method();
        const body = request.postData() ? JSON.parse(request.postData() as string) : {};
        let match: RegExpMatchArray | null;
        const hasToken = Boolean(request.headers()["authorization"]);
        if (state.guest && hasToken) state.guestRequestsWithToken.push(`${method} ${path}`);

        if (path === "/api/auth/refresh" && (state.guest || state.refreshFails)) {
            return json(route, { status: 401, code: "UNAUTHORIZED", message: "Oturum yok" }, 401);
        }
        if (path === "/api/auth/register" && method === "POST") {
            state.registrations.push({ username: body.username });
            return json(route, { status: "ok", message: "Kayıt başarılı" });
        }
        if (path === "/api/auth/login" || path === "/api/auth/refresh") {
            state.guest = false;
            state.refreshFails = false;
            state.tokenExpired = false;
        }
        if (hasToken && state.tokenExpired && !path.startsWith("/api/auth/")) {
            return json(route, { status: 401, code: "TOKEN_INVALID", message: "Oturumunuzun süresi doldu. Lütfen tekrar giriş yapın." }, 401);
        }
        if (!hasToken && !isPublic(method, path)) return route.fulfill({ status: 403, body: "" });

        if (path === "/api/auth/refresh" || path === "/api/auth/login") {
            return json(route, { status: "ok", role: state.role, message: "", username: state.username }, 200,
                { Authorization: "Bearer test-token" });
        }
        if (path === "/api/auth/logout") return route.fulfill({ status: 204 });
        if (path === "/api/cart") {
            if (method === "PUT") state.cart = body.items;
            return json(route, cartResponse(state));
        }
        if (path === "/api/user/categories" || path === "/api/user/brands") return json(route, []);
        if (path === "/api/products/search") {
            return json(route, { items: state.products, page: 0, size: 24, totalItems: state.products.length, totalPages: 1 });
        }
        if (path === "/api/products") return json(route, state.products);
        if ((match = path.match(/^\/api\/products\/(\d+)$/))) {
            const found = state.products.find((item) => item.id === Number(match![1]));
            return found ? json(route, found) : json(route, { status: 404, code: "NOT_FOUND", message: "Ürün yok" }, 404);
        }
        if (path === "/api/profile") return json(route, state.profile);
        if (path === "/api/orders") return json(route, state.orders);
        if (path === "/api/payments/availability") {
            return json(route, { available: state.paymentsAvailable, unavailableSince: state.paymentsAvailable ? null : "2026-11-18T10:00:00Z" });
        }
        if (path === "/api/payments/checkout" || /^\/api\/payments\/orders\/\d+\/pay$/.test(path)) {
            state.payments.push({ path, body });
            const existing = path.match(/orders\/(\d+)\/pay/);
            const orderId = existing ? Number(existing[1]) : 100 + state.orders.length;
            if (!existing) {
                state.orders.unshift(order(orderId, { paymentProcessing: true }));
                state.cart = [];
            }
            return json(route, { result: "processing", orderId, threeDSHtmlContent: null, checkoutFormContent: null });
        }
        if ((match = path.match(/^\/api\/payments\/orders\/(\d+)\/status$/))) {
            const answer = state.statusAnswers.shift() ?? { result: "processing" as PaymentResult };
            // Gerçek sunucu sonucu bekletir (long poll); anında cevapta "işleniyor" ekranı görünmeden geçiyordu.
            await new Promise((resolve) => setTimeout(resolve, 500));
            return json(route, { result: answer.result, message: answer.message ?? null });
        }
        if (path === "/api/guest/checkout" && method === "POST") {
            state.payments.push({ path, body });
            const orderId = 100 + state.orders.length;
            state.orders.unshift(order(orderId, {
                username: null, guestEmail: String(body.email).toLowerCase(), paymentProcessing: true,
                items: (body.items as { productId: number; quantity: number }[]).map((line) => {
                    const item = state.products.find((candidate) => candidate.id === line.productId);
                    return { productId: line.productId, productName: item?.name ?? "?", price: item?.price ?? 0, quantity: line.quantity };
                }),
            }));
            state.guestTokens[orderId] = guestToken(orderId);
            return json(route, {
                payment: { result: "processing", orderId, threeDSHtmlContent: null, checkoutFormContent: null },
                orderId, trackingToken: state.guestTokens[orderId],
            });
        }
        if ((match = path.match(/^\/api\/guest\/orders\/(\d+)(\/details|\/status|\/pay|\/cancel)?$/))) {
            const id = Number(match[1]);
            const found = state.orders.find((item) => item.id === id);
            if (!found || !state.guestTokens[id] || request.headers()["x-order-token"] !== state.guestTokens[id]) {
                return json(route, { status: 404, code: "RESOURCE_NOT_FOUND", message: "Sipariş bulunamadı." }, 404);
            }
            if (!match[2]) return json(route, found);
            if (match[2] === "/status") {
                const next = state.statusAnswers.shift() ?? { result: "processing" as PaymentResult };
                return json(route, { result: next.result, message: next.message ?? null });
            }
            if (match[2] === "/pay") {
                state.payments.push({ path, body });
                return json(route, { result: "processing", orderId: id, threeDSHtmlContent: null, checkoutFormContent: null });
            }
            if (match[2] === "/cancel") {
                state.cancelled.push(id);
                state.orders = state.orders.map((item) => (item.id === id ? { ...item, status: "CANCELLED" } : item));
                return route.fulfill({ status: 204 });
            }
            return json(route, orderDetail(found));
        }
        if ((match = path.match(/^\/api\/orders\/(\d+)\/details$/))) {
            const found = state.orders.find((item) => item.id === Number(match![1]));
            return found ? json(route, orderDetail(found))
                : json(route, { status: 404, code: "RESOURCE_NOT_FOUND", message: "Sipariş bulunamadı." }, 404);
        }
        if ((match = path.match(/^\/api\/payments\/orders\/(\d+)\/cancel$/))) {
            const id = Number(match[1]);
            state.cancelled.push(id);
            state.orders = state.orders.map((item) => (item.id === id ? { ...item, status: "CANCELLED" } : item));
            return route.fulfill({ status: 204 });
        }

        if (path === "/api/admin/orders" && method === "GET") {
            state.listRequests += 1;
            const page = Number(url.searchParams.get("page") ?? 0);
            const size = Number(url.searchParams.get("size") ?? 50);
            const found = state.adminOrders.filter((item) => matchesQuery(item, url.searchParams.get("q") ?? ""));
            return json(route, {
                items: found.slice(page * size, (page + 1) * size), page, size,
                totalItems: found.length, totalPages: Math.ceil(found.length / size),
            });
        }
        if (path === "/api/admin/orders/stats") {
            return json(route, { trendWindowDays: 7, topProducts: [], topCategories: [], trendingProducts: [], trendingCategories: [] });
        }
        if ((match = path.match(/^\/api\/admin\/orders\/(\d+)\/status$/)) && method === "PATCH") {
            const id = Number(match[1]);
            state.statusPatches.push({ id, status: body.status });
            const planned = state.statusPatchAnswers.shift();
            if (planned && "gate" in planned) return answer(route, await planned.gate);
            if (planned) return answer(route, planned);
            state.adminOrders = state.adminOrders.map((item) => (item.id === id ? { ...item, status: body.status } : item));
            return json(route, state.adminOrders.find((item) => item.id === id));
        }
        if ((match = path.match(/^\/api\/admin\/orders\/(\d+)\/shipment(\/retry)?$/)) && method === "POST") {
            state.shipmentRequests.push({ path, body: request.postData() ? body : null });
            const planned = state.shipmentAnswers.shift();
            if (planned === "abort") return route.abort("failed");
            if (planned === "hang") return new Promise<void>(() => { /* hiç cevap verilmez */ });
            if (planned && "gate" in planned) return answer(route, await planned.gate);
            if (planned) return answer(route, planned);
            const updated = requestShipment(state, Number(match[1]));
            return updated
                ? json(route, updated, 202)
                : json(route, { status: 404, code: "RESOURCE_NOT_FOUND", message: "Sipariş bulunamadı." }, 404);
        }

        if (path === "/api/admin/products" && method === "GET") {
            state.adminProductRequests.push(url.search);
            const q = (url.searchParams.get("q") ?? "").toLocaleLowerCase("tr-TR");
            const stock = url.searchParams.get("stock") ?? "all";
            const page = Number(url.searchParams.get("page") ?? 0);
            const size = Number(url.searchParams.get("size") ?? 20);
            const matching = state.products.filter((item) => !q || [item.name, item.brandName, ...item.categoryNames]
                .some((text) => (text ?? "").toLocaleLowerCase("tr-TR").includes(q))).sort((a, b) => b.id - a.id);
            const byStock = (key: string) => matching.filter((item) => key === "in" ? item.stock > 0
                : key === "low" ? item.stock < 5 : key === "out" ? item.stock <= 0 : true);
            const found = byStock(stock);
            return json(route, {
                items: found.slice(page * size, (page + 1) * size), page, size, totalItems: found.length,
                totalPages: Math.ceil(found.length / size),
                counts: { all: matching.length, inStock: byStock("in").length, lowStock: byStock("low").length, outOfStock: byStock("out").length },
            });
        }
        if ((match = path.match(/^\/api\/admin\/products\/(\d+)$/)) && method === "DELETE") {
            const id = Number(match[1]);
            state.products = state.products.filter((item) => item.id !== id);
            return route.fulfill({ status: 204 });
        }

        // Varsayılan: bu kurulumda yapay zekâ aç/kapat düğmesi yok (şerit görünmez). Düğme testi kendi yanıtını verir.
        if (path === "/api/admin/review-ai/power" && method === "GET") {
            return json(route, { state: "DISABLED", summaryOn: false, pendingReviews: 0 });
        }
        if (await handleReviewRoute(route, state.reviews, { method, path, url, body, role: state.role })) return;
        if (await handleQuestionRoute(route, state.questions, { method, path, body, guest: !hasToken })) return;
        if (await handleProductTypeRoute(route, state.productTypes, { method, path, body })) return;
        if (await handleReturnRoute(route, state.returns, { method, path, url, body }, (id, guest) => {
            const found = state.orders.find((item) => item.id === id);
            if (!found) return undefined;
            if (!guest) return found.username ? found : undefined;
            return state.guestTokens[id] && request.headers()["x-order-token"] === state.guestTokens[id] ? found : undefined;
        })) return;

        state.unknown.push(`${method} ${path}`);
        return json(route, { status: 404, code: "NOT_FOUND", message: "Testte tanımsız istek" }, 404);
    });
    return state;
}
