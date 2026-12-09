import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, product, trackConsoleErrors, type MockState } from "./mock-api";
import { storeReview, type MockReview } from "./mock-reviews";
import type { AdminReview } from "../src/types/reviews";

/**
 * Tester (QA): /admin/reviews (P18) kırma denemeleri. Kırmızı kalan her test bir hatayı gösterir;
 * yeşil olanlar regresyon testidir.
 */

const row = (page: Page, username: string) => page.getByRole("row").filter({ hasText: username });
const actions = (state: MockState) => state.reviews.requests.filter((request) => request.method !== "GET")
    .map((request) => `${request.method} ${request.path}`);

async function openAdmin(page: Page, reviews: MockReview[], setup: (state: MockState) => void = () => {}, path = "/admin/reviews") {
    const errors = trackConsoleErrors(page);
    const state = newState({ role: "ADMIN", username: "yonetici", products: [product(1, "Elma", 10), product(2, "Armut", 15)] });
    state.reviews.reviews = reviews;
    setup(state);
    await mockBackend(page, state);
    await page.goto(path);
    await expect(page.getByRole("heading", { name: "Yorumlar", level: 1 })).toBeVisible();
    return { state, errors };
}

// ---------------------------------------------------------------------------------------------
// QA-A1: Gizle/Reddet sunucu hatası ya da ağ hatası alınca pencere kapanıyor, yazılan not kayboluyor.
// ---------------------------------------------------------------------------------------------

test("QA-A1: gizleme isteği başarısız olursa (500) pencere açık kalır, yazılan not kaybolmaz, hata pencerede görünür", async ({ page }) => {
    const { state } = await openAdmin(page, [storeReview(1, { status: "PUBLISHED" })]);
    state.reviews.planned.push({ key: "POST /api/admin/reviews/1/hide", answer: { status: 500, body: { status: 500, code: "INTERNAL_ERROR", message: "x" } } });
    await row(page, "kullanici1").getByRole("button", { name: "Gizle" }).click();
    const dialog = page.getByRole("dialog");
    await dialog.getByLabel("Gizleme notu").fill("Reklam içeriyor, uzun bir açıklama yazdım.");
    await dialog.getByRole("button", { name: "Gizle" }).click();
    await expect(page.getByText("Bir sorun oluştu. Lütfen biraz sonra tekrar deneyin.")).toBeVisible();
    await expect(dialog).toBeVisible();
    await expect(dialog.getByLabel("Gizleme notu")).toHaveValue("Reklam içeriyor, uzun bir açıklama yazdım.");
});

test("QA-A1b: gizleme sırasında bağlantı koparsa pencere açık kalır, not kaybolmaz", async ({ page }) => {
    const { state } = await openAdmin(page, [storeReview(1, { status: "PUBLISHED" })]);
    state.reviews.planned.push({ key: "POST /api/admin/reviews/1/hide", answer: "abort" });
    await row(page, "kullanici1").getByRole("button", { name: "Gizle" }).click();
    const dialog = page.getByRole("dialog");
    await dialog.getByLabel("Gizleme notu").fill("Bağlantı kopsa da bu not durmalı.");
    await dialog.getByRole("button", { name: "Gizle" }).click();
    await expect(page.getByText("Bağlantı kurulamadı. Lütfen tekrar deneyin.")).toBeVisible();
    await expect(dialog.getByLabel("Gizleme notu")).toHaveValue("Bağlantı kopsa da bu not durmalı.");
});

// ---------------------------------------------------------------------------------------------
// QA-A2: Son sayfadaki son yorum işlenince sayfa numarası geçersiz kalıyor: "yorum yok" ve "Sayfa 2 / 1".
// ---------------------------------------------------------------------------------------------

test("QA-A2: son sayfadaki tek yorum yayımlanınca liste boş kalmaz, geçerli son sayfaya döner", async ({ page }) => {
    const pending = Array.from({ length: 21 }, (_, index) => storeReview(index + 1, {
        status: "IN_REVIEW", createdAt: `2026-11-${String(index + 1).padStart(2, "0")}T09:00:00Z`,
    }));
    const { state } = await openAdmin(page, pending, () => {}, "/admin/reviews?status=IN_REVIEW&page=1");
    await expect(page.getByText("Sayfa 2 / 2")).toBeVisible();
    await expect(page.locator("tbody tr")).toHaveCount(1);
    await row(page, "kullanici1").getByRole("button", { name: "Yayımla" }).click();
    await expect.poll(() => actions(state)).toEqual(["POST /api/admin/reviews/1/publish"]);

    // Hâlâ 20 yorum incelemede: liste boş görünmemeli, "Sayfa 2 / 1" yazmamalı.
    await expect(page.getByText("Bu süzgeçlere uyan yorum yok.")).toHaveCount(0);
    await expect(page.locator("tbody tr")).toHaveCount(20);
});

// ---------------------------------------------------------------------------------------------
// QA-A3: URL'de geçersiz durum değeri: süzgeç "Tüm durumlar" görünür ama istek geçersiz değerle gider.
// ---------------------------------------------------------------------------------------------

test("QA-A3: URL'deki tanınmayan durum/puan değeri isteğe gönderilmez (seçim kutusu ile istek tutarlı)", async ({ page }) => {
    const { state } = await openAdmin(page, [storeReview(1)], () => {}, "/admin/reviews?status=HACK&rating=9");
    await expect(row(page, "kullanici1")).toBeVisible();
    await expect(page.getByLabel("Durum")).toHaveValue("");
    const listQueries = state.reviews.requests.filter((request) => request.path === "/api/admin/reviews").map((request) => request.query);
    for (const query of listQueries) {
        expect(query).not.toContain("status=HACK");
        expect(query).not.toContain("rating=9");
    }
});

// ---------------------------------------------------------------------------------------------
// Regresyon (yeşil olması beklenir).
// ---------------------------------------------------------------------------------------------

test("QA-AG1: misafir /admin/reviews açamaz, giriş sayfasına gider; yönetici API'si çağrılmaz", async ({ page }) => {
    const state = newState();
    await mockBackend(page, state);
    await page.addInitScript(() => { localStorage.removeItem("username"); localStorage.removeItem("role"); });
    await page.goto("/admin/reviews");
    await expect(page).toHaveURL(/\/login/);
    expect(state.reviews.requests.filter((request) => request.path.startsWith("/api/admin"))).toEqual([]);
});

test("QA-AG2: yönetici ekranında ürün adı, kullanıcı, görünen isim, metin, not ve yasaklı kelimedeki HTML düz metin", async ({ page }) => {
    const payload = "<img src=x onerror=\"window.__xss=1\"><b>kalin</b>";
    const item: AdminReview = {
        id: 1, productId: 1, productName: `Ürün ${payload}`, rating: 3, text: `Metin ${payload}`, displayName: `İsim ${payload}`,
        status: "HIDDEN", filterReasons: ["<script>x</script>"], rejectReason: null, hideNote: `Not ${payload}`,
        createdAt: "2026-11-20T09:00:00Z", editedAt: null, updatedAt: "2026-11-20T09:00:00Z", helpfulCount: 0,
        user: { id: 9, username: `user${payload}`, firstName: payload, lastName: null, email: `${payload}@x.com` }, purchaseValid: true,
    };
    const { state } = await openAdmin(page, [], (mock) => {
        mock.reviews.planned.push({ key: "GET /api/admin/reviews", answer: { status: 200, body: { items: [item], page: 0, size: 20, totalItems: 1, totalPages: 1 } } });
        mock.reviews.planned.push({ key: "GET /api/admin/reviews", answer: { status: 200, body: { items: [item], page: 0, size: 20, totalItems: 1, totalPages: 1 } } });
        mock.reviews.filterTerms = [{ id: 1, term: payload, matchType: "WORD", active: true, severe: false, createdAt: "2026-11-20T09:00:00Z" }];
    });
    await expect(page.getByRole("link", { name: `Ürün ${payload}` })).toBeVisible();
    await expect(page.locator("tbody")).toContainText(`Not ${payload}`);
    await expect(page.locator("tbody")).toContainText("Filtre: diğer");
    await page.getByRole("tab", { name: "Yasaklı kelimeler" }).click();
    await expect(page.getByRole("columnheader", { name: "Kelime" })).toBeVisible();
    await expect(page.getByRole("cell", { name: payload, exact: true })).toBeVisible();
    expect(await page.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined();
    expect(await page.locator("main img, main b:text('kalin')").count()).toBe(0);
    expect(state.unknown).toEqual([]);
});

test("QA-AG3: 'Yayımla' çift tıklamada tek istek gider", async ({ page }) => {
    const { state } = await openAdmin(page, [storeReview(1, { status: "IN_REVIEW" })]);
    await row(page, "kullanici1").getByRole("button", { name: "Yayımla" }).dblclick();
    await expect(row(page, "kullanici1")).toContainText("Yayında");
    expect(actions(state)).toEqual(["POST /api/admin/reviews/1/publish"]);
});
