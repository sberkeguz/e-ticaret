import { expect, test } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors } from "./mock-api";

/** Ürün türleri (adım 15): türü belirsiz ürüne tür seçme, kategoriye tür verme, ürün düzenlemede tür. */

test("admin türü belirsiz ürüne tür seçer, kategoriye tür verir ve geri alır", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ role: "ADMIN", username: "admin" });
    state.productTypes.unknown = [
        { productId: 7, name: "Gizemli Kutu", active: true, categories: ["Fırsatlar"] },
        { productId: 8, name: "Eski Ürün", active: false, categories: [] },
    ];
    state.productTypes.categories = [
        { categoryId: 3, name: "Meyve", adminType: null, fromName: ["gida"] },
        { categoryId: 4, name: "Fırsatlar", adminType: null, fromName: [] },
    ];
    await mockBackend(page, state);
    await page.goto("/admin/product-types");

    await expect(page.getByRole("heading", { name: "Türü belirsiz ürünler (2)" })).toBeVisible();
    const box = page.getByRole("listitem", { name: "Ürün Gizemli Kutu" });
    await expect(box).toContainText("Kategoriler: Fırsatlar");
    await expect(page.getByRole("listitem", { name: "Ürün Eski Ürün" })).toContainText("Pasif");
    await box.getByLabel("Tür seçin").selectOption("kitap");
    await expect(page.getByRole("status")).toContainText("\"Gizemli Kutu\" için tür kaydedildi.");
    await expect(page.getByRole("heading", { name: "Türü belirsiz ürünler (1)" })).toBeVisible();
    await expect(box).toBeHidden();

    const row = page.getByRole("row", { name: /Meyve/ });
    await expect(row).toContainText("Gıda");
    await page.getByLabel("Fırsatlar türü").selectOption("elektronik");
    await expect(page.getByRole("status")).toContainText("\"Fırsatlar\" kategorisinin türü kaydedildi.");
    await expect(page.getByLabel("Fırsatlar türü")).toHaveValue("elektronik");
    await page.getByLabel("Fırsatlar türü").selectOption("");
    await expect(page.getByRole("status")).toContainText("yeniden adından tür alıyor");

    expect(state.productTypes.saved).toEqual([
        { target: "product", id: 7, type: "kitap" },
        { target: "category", id: 4, type: "elektronik" },
        { target: "category", id: 4, type: null },
    ]);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("ürün düzenleme sayfasında tür ve kaynağı görünür, admin seçimi kaydedilir ve kaldırılır", async ({ page }) => {
    const state = newState({ role: "ADMIN", username: "admin" });
    state.productTypes.products[1] = { productId: 1, name: "Elma", types: ["elektronik"], source: "AI", confidence: 0.991, adminType: null };
    await mockBackend(page, state);
    await page.route("**/api/admin/categories", (route) => route.fulfill({ status: 200, contentType: "application/json", body: "[]" }));
    await page.route("**/api/admin/brands", (route) => route.fulfill({ status: 200, contentType: "application/json", body: "[]" }));
    await page.goto("/admin/products/1/edit");

    const section = page.getByRole("region", { name: "Ürün türü" });
    await expect(section.getByRole("status")).toContainText("Şu anki tür: Elektronik (yapay zekâ tahmini, %99 emin)");
    await section.getByLabel("Türü siz seçin").selectOption("gida");
    await expect(section.getByRole("status")).toContainText("Şu anki tür: Gıda (sizin seçiminiz)");
    await section.getByLabel("Türü siz seçin").selectOption("");
    await expect(section.getByRole("status")).toContainText("belirsiz");
    expect(state.productTypes.saved).toEqual([
        { target: "product", id: 1, type: "gida" },
        { target: "product", id: 1, type: null },
    ]);
    expect(state.unknown).toEqual([]);
});
