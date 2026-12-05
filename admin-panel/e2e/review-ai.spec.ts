import { expect, test, type Page, type Route } from "@playwright/test";
import { mockBackend, newState, product, trackConsoleErrors } from "./mock-api";
import { storeReview } from "./mock-reviews";

/** Yorum yapay zekâsı: müşteri konu süzgeci, yönetici çelişki kuyruğu ve konu yönetimi. */

const send = (route: Route, body: unknown, status = 200) =>
    route.fulfill({ status, contentType: "application/json", body: JSON.stringify(body) });

test("müşteri konuya göre süzer: istek topic ile gider, adres korunur, tekrar tıklayınca süzgeç kalkar", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState();
    state.reviews.reviews = [storeReview(1, { status: "PUBLISHED" })];
    await mockBackend(page, state);
    const listQueries: string[] = [];
    await page.route("**/api/products/1/reviews/topics", (route) => send(route, [{ id: 5, name: "Kargo", count: 3 }, { id: 6, name: "Beden", count: 1 }]));
    await page.route((url) => url.pathname === "/api/products/1/reviews", async (route) => {
        listQueries.push(new URL(route.request().url()).search);
        await route.fallback();
    });
    await page.goto("/product/1");

    const chips = page.getByRole("list", { name: "Konuya göre süz" });
    await expect(chips.getByRole("button", { name: "Tümü" })).toHaveAttribute("aria-pressed", "true");
    await chips.getByRole("button", { name: /Kargo/ }).click();
    await expect(chips.getByRole("button", { name: /Kargo/ })).toHaveAttribute("aria-pressed", "true");
    await expect(page).toHaveURL(/[?&]topic=5/);
    await expect.poll(() => listQueries.some((q) => q.includes("topic=5"))).toBe(true);

    await chips.getByRole("button", { name: /Kargo/ }).click();
    await expect(page).not.toHaveURL(/topic=/);
    expect(errors).toEqual([]);
});

test("konu yoksa süzgeç görünmez; adresteki geçersiz konu kaldırılır", async ({ page }) => {
    const state = newState();
    state.reviews.reviews = [storeReview(1, { status: "PUBLISHED" })];
    await mockBackend(page, state);
    await page.route("**/api/products/1/reviews/topics", (route) => send(route, []));
    await page.goto("/product/1?topic=99");
    await expect(page.getByRole("heading", { name: "Elma" })).toBeVisible();
    await expect(page.getByRole("list", { name: "Konuya göre süz" })).toHaveCount(0);
    await expect(page).not.toHaveURL(/topic=/);
});

async function openAdmin(page: Page, tab: string) {
    const state = newState({ role: "ADMIN", username: "yonetici", products: [product(1, "Elma", 10)] });
    await mockBackend(page, state);
    const posts: { path: string; body: unknown }[] = [];
    await page.route((url) => url.pathname.startsWith("/api/admin/review-ai/"), async (route) => {
        const request = route.request();
        const path = new URL(request.url()).pathname;
        if (request.method() !== "GET") {
            posts.push({ path, body: request.postDataJSON() as unknown });
            if (path.startsWith("/api/admin/review-ai/mismatches/")) return send(route, { status: 409, code: "REVIEW_CHANGED" }, 409);
            return send(route, { id: 1, code: "AI-1", name: "Kumaş", status: "ACTIVE", origin: "AI", productTypes: null, keywords: null, proposedCount: 60, mergedInto: null, reviewCount: 60 });
        }
        if (path === "/api/admin/review-ai/mismatches") {
            return send(route, { total: 1, items: [{ reviewId: 42, productId: 1, productName: "Elma", rating: 5, text: "Berbat, iki günde bozuldu.", state: "QUEUE", mismatchScore: 0.62, sentimentPositive: 0.71, analyzedAt: "2026-12-05T10:00:00Z", inputHash: "5d41402abc4b2a76b9719d911017c592" }] });
        }
        if (path === "/api/admin/review-ai/topics") {
            return send(route, [
                { id: 1, code: "AI-1", name: "Kumaş", status: "PROPOSED", origin: "AI", productTypes: "Giyim", keywords: "kumaş, ince", proposedCount: 60, mergedInto: null, reviewCount: 60 },
                { id: 2, code: "KRG", name: "Kargo/Teslimat", status: "ACTIVE", origin: "SEED", productTypes: null, keywords: null, proposedCount: null, mergedInto: null, reviewCount: 10 },
                { id: 3, code: "PKT", name: "Paketleme", status: "ACTIVE", origin: "SEED", productTypes: null, keywords: null, proposedCount: null, mergedInto: null, reviewCount: 4 },
            ]);
        }
        return send(route, { code: "NOT_FOUND" }, 404);
    });
    await page.goto(`/admin/reviews?tab=${tab}`);
    return posts;
}

test("çelişki kuyruğu: karar metnin imzasıyla gider; yorum değiştiyse uyarı çıkar", async ({ page }) => {
    const posts = await openAdmin(page, "mismatch");
    await expect(page.getByText("Berbat, iki günde bozuldu.")).toBeVisible();
    await expect(page.getByText("Çelişki modeli: %62 · Metin olumlu: %71")).toBeVisible();
    await page.getByRole("button", { name: "Çelişki var (sayma)" }).click();
    await expect(page.getByRole("alert")).toContainText("Yorum siz bakarken değişti");
    expect(posts).toEqual([{ path: "/api/admin/review-ai/mismatches/42", body: { decision: "MISMATCH", inputHash: "5d41402abc4b2a76b9719d911017c592" } }]);
});

test("konular: öneri onaylanır, birleştirme onay penceresinden sonra gider", async ({ page }) => {
    const posts = await openAdmin(page, "topics");
    await expect(page.getByRole("heading", { name: "Yapay zekâ önerileri (1)" })).toBeVisible();
    await page.getByRole("row").filter({ hasText: "Kumaş" }).getByRole("button", { name: "Onayla" }).click();
    await expect.poll(() => posts.map((p) => p.path)).toContain("/api/admin/review-ai/topics/1/approve");

    await page.getByLabel("Paketleme konusunu şununla birleştir").selectOption({ label: "Kargo/Teslimat" });
    await page.getByRole("row").filter({ has: page.getByRole("cell", { name: "Paketleme", exact: true }) })
        .getByRole("button", { name: "Birleştir" }).click();
    await expect(page.getByRole("dialog")).toContainText("Kargo/Teslimat");
    expect(posts.map((p) => p.path)).not.toContain("/api/admin/review-ai/topics/3/merge");
    await page.getByRole("dialog").getByRole("button", { name: "Birleştir" }).click();
    await expect.poll(() => posts.find((p) => p.path === "/api/admin/review-ai/topics/3/merge")?.body).toEqual({ targetId: 2 });
});
