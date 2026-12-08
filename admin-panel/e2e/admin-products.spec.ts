import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, product, trackConsoleErrors, type MockState } from "./mock-api";

/** Yönetici ürün listesi (/admin/products): sunucuda sayfalama, arama ve stok süzgeci. */

const rows = (page: Page) => page.locator("tbody tr");
/** Geliştirme modunda (React StrictMode) açılış isteği iki kez gider; art arda aynı istekler bir sayılır. */
const requests = (state: MockState) => state.adminProductRequests.filter((query, index, all) => query !== all[index - 1]);

/** 45 ürün: #1-#5 tükenmiş, #6-#8 az kalan (2 adet), kalanı 10 adet. #45 en yeni. */
async function openProducts(page: Page, setup: (state: MockState) => void = () => {}, path = "/admin/products") {
    const errors = trackConsoleErrors(page);
    const state = newState({
        role: "ADMIN", username: "yonetici",
        products: Array.from({ length: 45 }, (_, index) => {
            const id = index + 1;
            return product(id, id === 45 ? "Kırmızı Elma" : `Ürün ${id}`, 10, id <= 5 ? 0 : id <= 8 ? 2 : 10);
        }),
    });
    setup(state);
    await mockBackend(page, state);
    await page.goto(path);
    await expect(page.getByRole("heading", { name: "Ürünler", level: 1 })).toBeVisible();
    return { state, errors };
}

test("liste 20'şer gelir, sayfalar arasında gezilir; kartlar sunucunun sayılarını gösterir", async ({ page }) => {
    const { state, errors } = await openProducts(page);

    await expect(rows(page)).toHaveCount(20);
    await expect(rows(page).first()).toContainText("Kırmızı Elma");
    await expect(page.getByText("45 ürün", { exact: true })).toBeVisible();
    await expect(page.getByText("Sayfa 1 / 3")).toBeVisible();
    const cards = page.getByRole("region", { name: "Stok filtresi" });
    await expect(cards.getByRole("button", { name: /Toplam ürün/ })).toContainText("45");
    await expect(cards.getByRole("button", { name: /Stokta bulunan/ })).toContainText("40");
    await expect(cards.getByRole("button", { name: /Az kalan/ })).toContainText("8");
    await expect(cards.getByRole("button", { name: /Stokta olmayan/ })).toContainText("5");

    await page.getByRole("button", { name: "Sonraki" }).click();
    await page.getByRole("button", { name: "Sonraki" }).click();
    await expect(page.getByText("Sayfa 3 / 3")).toBeVisible();
    await expect(rows(page)).toHaveCount(5);
    await expect(page.getByRole("button", { name: "Sonraki" })).toBeDisabled();
    expect(requests(state).map((query) => new URLSearchParams(query).get("page"))).toEqual(["0", "1", "2"]);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("arama yazma bitince tek istekle gider ve ilk sayfaya döner", async ({ page }) => {
    const { state, errors } = await openProducts(page);
    await page.getByRole("button", { name: "Sonraki" }).click();
    await expect(page.getByText("Sayfa 2 / 3")).toBeVisible();

    await page.getByLabel("Ürün ara").pressSequentially("elma", { delay: 30 });
    await expect(rows(page)).toHaveCount(1);
    await expect(rows(page).first()).toContainText("Kırmızı Elma");
    await expect(page.locator(".pager")).toHaveCount(0);

    const last = new URLSearchParams(state.adminProductRequests.at(-1));
    expect(last.get("q")).toBe("elma");
    expect(last.get("page")).toBe("0");
    // Harf harf istek gitmez: ilk açılış + 2. sayfa + arama.
    expect(requests(state)).toHaveLength(3);
    expect(errors).toEqual([]);
});

test("stok kartı süzer, adresteki ?stock=low ile açılır", async ({ page }) => {
    const { state, errors } = await openProducts(page, () => {}, "/admin/products?stock=low");
    await expect(rows(page)).toHaveCount(8);
    expect(new URLSearchParams(state.adminProductRequests[0]).get("stock")).toBe("low");

    await page.getByRole("button", { name: /Stokta olmayan/ }).click();
    await expect(rows(page)).toHaveCount(5);
    await expect(page.getByRole("button", { name: /Stokta olmayan/ })).toHaveAttribute("aria-pressed", "true");
    await expect(page.getByLabel("Stok durumu")).toHaveValue("out");

    await page.getByLabel("Ürün ara").fill("yok böyle ürün");
    await expect(page.getByRole("heading", { name: "Eşleşen ürün bulunamadı" })).toBeVisible();
    expect(errors).toEqual([]);
});

test("son sayfanın son ürünü silinince önceki sayfaya geçilir, sayılar güncellenir", async ({ page }) => {
    const { state, errors } = await openProducts(page, (s) => { s.products = s.products.slice(0, 21); });
    await page.getByRole("button", { name: "Sonraki" }).click();
    await expect(rows(page)).toHaveCount(1);
    await expect(rows(page).first()).toContainText("Ürün 1");

    page.once("dialog", (dialog) => { void dialog.accept(); });
    await rows(page).first().getByRole("button", { name: "Sil" }).click();

    await expect(rows(page)).toHaveCount(20);
    await expect(page.locator(".pager")).toHaveCount(0);
    await expect(page.getByRole("button", { name: /Toplam ürün/ })).toContainText("20");
    expect(state.products.some((item) => item.id === 1)).toBe(false);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("boş katalogda ilk ürün çağrısı görünür", async ({ page }) => {
    const { errors } = await openProducts(page, (s) => { s.products = []; });
    await expect(page.getByRole("heading", { name: "Kataloğunuz henüz boş" })).toBeVisible();
    await expect(page.getByRole("link", { name: "+ İlk ürünü oluştur" })).toBeVisible();
    expect(errors).toEqual([]);
});
