import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, order, trackConsoleErrors, type MockState } from "./mock-api";
import { storeReview } from "./mock-reviews";

/** Siparişlerim: teslim edilen her ürün satırında "Değerlendir" bağlantısı ve yorum durumu (P17). */

const twoItems = [
    { productId: 1, productName: "Elma", price: 10, quantity: 1 },
    { productId: 2, productName: "Armut", price: 15, quantity: 2 },
];

async function openOrders(page: Page, setup: (state: MockState) => void) {
    const errors = trackConsoleErrors(page);
    const state = newState();
    setup(state);
    await mockBackend(page, state);
    await page.goto("/orders");
    await expect(page.getByRole("article").first()).toBeVisible();
    return { state, errors };
}

const line = (page: Page, name: string) => page.locator(".order-line").filter({ has: page.getByRole("link", { name, exact: true }) });

test("teslim edilen siparişte yorumsuz ürüne 'Değerlendir', yorumlu ürüne 'Değerlendirmeni gör / düzenle' ve durum", async ({ page }) => {
    const { state, errors } = await openOrders(page, (mock) => {
        mock.orders = [order(1, { status: "DELIVERED", items: twoItems })];
        mock.reviews.reviews = [storeReview(5, { productId: 1, mine: true, status: "IN_REVIEW" })];
    });
    const reviewed = line(page, "Elma").getByRole("link", { name: "Değerlendirmeni gör / düzenle" });
    await expect(reviewed).toHaveAttribute("href", "/product/1#reviews");
    await expect(line(page, "Elma")).toContainText("İncelemede");
    const write = line(page, "Armut").getByRole("link", { name: "Değerlendir", exact: true });
    await expect(write).toHaveAttribute("href", "/product/2#reviews");
    expect(state.reviews.requests.filter((request) => request.path === "/api/reviews/mine")).toHaveLength(1);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("teslim edilmemiş siparişlerde bağlantı yok", async ({ page }) => {
    await openOrders(page, (mock) => {
        mock.orders = [
            order(1, { status: "PREPARING", items: twoItems }),
            order(2, { status: "SHIPPED", items: twoItems }),
            order(3, { status: "CANCELLED", items: twoItems }),
        ];
    });
    await expect(page.getByRole("article")).toHaveCount(3);
    await expect(page.getByRole("link", { name: /^Değerlendir/ })).toHaveCount(0);
});

test("'Değerlendir' ürün sayfasının değerlendirme bölümünü açar", async ({ page }) => {
    await openOrders(page, (mock) => {
        mock.orders = [order(1, { status: "DELIVERED", items: twoItems })];
        mock.reviews.eligibility[2] = "CAN_REVIEW";
    });
    await line(page, "Armut").getByRole("link", { name: "Değerlendir", exact: true }).click();
    await expect(page).toHaveURL(/\/product\/2#reviews$/);
    await expect(page.getByRole("form", { name: "Değerlendirme formu" })).toBeInViewport();
});

test("yorumlarım yüklenemezse yine 'Değerlendir' bağlantısı çıkar, teknik metin görünmez", async ({ page }) => {
    await openOrders(page, (mock) => {
        mock.orders = [order(1, { status: "DELIVERED", items: twoItems })];
        mock.reviews.planned.push({ key: "GET /api/reviews/mine", answer: { status: 500, body: "<html>Internal Server Error</html>" } });
    });
    await expect(page.getByRole("link", { name: "Değerlendir", exact: true })).toHaveCount(2);
    await expect(page.getByText("Internal Server Error")).toHaveCount(0);
});

test("375 px: yatay kaydırma yok, bağlantılar en az 44 px", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await openOrders(page, (mock) => {
        mock.orders = [order(1, { status: "DELIVERED", items: [
            { productId: 1, productName: "Çok uzun adlı bir ürün ".repeat(4), price: 10, quantity: 1 },
            { productId: 2, productName: "Armut", price: 15, quantity: 2 },
        ] })];
        mock.reviews.reviews = [storeReview(5, { productId: 1, mine: true, status: "REJECTED" })];
    });
    const links = page.getByRole("link", { name: /^Değerlendir/ });
    await expect(links).toHaveCount(2);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
    for (const link of await links.all()) {
        const box = await link.boundingBox();
        expect(box!.height).toBeGreaterThanOrEqual(44);
    }
});
