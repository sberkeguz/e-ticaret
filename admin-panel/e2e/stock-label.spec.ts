import { expect, test } from "@playwright/test";
import { mockBackend, newState, product } from "./mock-api";

/** Sahip kararı (2026-12-02): tam stok sayısı yalnızca son 10 adette görünür. */
const CASES: Array<[number, string]> = [
    [250, "Stokta 100+ ürün var"], [100, "Stokta 100+ ürün var"],
    [99, "Stokta 50+ ürün var"], [50, "Stokta 50+ ürün var"],
    [49, "Stokta 25+ ürün var"], [25, "Stokta 25+ ürün var"],
    [24, "Stokta 10+ ürün var"], [11, "Stokta 10+ ürün var"],
    [10, "Son 10 adet"], [1, "Son 1 adet"],
    [0, "Tükendi"],
];

for (const guest of [true, false]) {
    test(`stok yazısı kartta (${guest ? "misafir" : "girişli"})`, async ({ page }) => {
        await mockBackend(page, newState({
            guest, products: CASES.map(([stock], index) => product(index + 1, `Ürün${stock}x`, 10, stock)),
        }));
        await page.goto("/home");
        for (const [stock, label] of CASES) {
            const card = page.getByRole("article").filter({ has: page.getByRole("heading", { name: `Ürün${stock}x`, exact: true }) });
            await expect(card.locator(".store-stock")).toHaveText(label);
        }
    });
}

for (const [stock, label] of CASES) {
    test(`stok yazısı ürün sayfasında: ${stock} → ${label}`, async ({ page }) => {
        await mockBackend(page, newState({ guest: true, products: [product(1, "Elma", 10, stock)] }));
        await page.goto("/product/1");
        await expect(page.locator(".store-stock").first()).toHaveText(label);
        // Açıklamadaki satır da tam sayıyı vermez.
        await expect(page.getByRole("main").getByText("adet bulunmaktadır")).toHaveCount(0);
        if (stock > 10) await expect(page.locator("body")).not.toContainText(`Stokta ${stock} adet`);
    });
}
