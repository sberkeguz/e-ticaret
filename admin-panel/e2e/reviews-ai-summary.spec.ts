import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, product, trackConsoleErrors, type MockState } from "./mock-api";
import { storeReview } from "./mock-reviews";
import type { AiSummary } from "../src/types/reviews";

/**
 * P19: ürün sayfasındaki "Değerlendirme Özeti" (yapay zekâ) kutusu ve ürün kartındaki puan ("4,8 ★ (166)").
 * Kabul kriterleri 55–58 ve 63; 59 (375 px) kutu için.
 */

const section = (page: Page) => page.getByRole("region", { name: "Değerlendirmeler" });
const box = (page: Page) => page.getByRole("region", { name: "Değerlendirme Özeti" });
const card = (page: Page, name: string) => page.locator("article.store-product").filter({ has: page.getByRole("link", { name, exact: true }) });

/** 27 Kasım 22:30 UTC = 28 Kasım 01:30 İstanbul: tarih Türkiye saatine göre yazılmalı. */
const summary = (text: string, overrides: Partial<AiSummary> = {}): AiSummary => ({
    text, basedOnReviewCount: 52, generatedAt: "2026-11-27T22:30:00Z", ...overrides,
});

/** Yayındaki metinli `count` yorum (kutu için en az 5 gerekir). */
const textReviews = (count: number) => Array.from({ length: count }, (_, index) => storeReview(index + 1));

async function openProduct(page: Page, setup: (state: MockState) => void) {
    const errors = trackConsoleErrors(page);
    const state = newState();
    state.reviews.reviews = textReviews(6);
    setup(state);
    await mockBackend(page, state);
    await page.goto("/product/1");
    await expect(page.getByRole("heading", { level: 1, name: "Elma" })).toBeVisible();
    return { state, errors };
}

const LONG = `${"Müşteriler ürünün tazeliğinden ve paketlemesinden memnun. ".repeat(8)}Bazıları kargonun geç geldiğini belirtiyor. SON-CÜMLE.`;

// ---- Özet kutusu (55–58) ----

test("aiSummary null: kutu hiç görünmez, bölümün geri kalanı çalışır", async ({ page }) => {
    const { errors } = await openProduct(page, () => {});
    await expect(section(page)).toContainText("6 Değerlendirme");
    await expect(section(page).getByRole("list", { name: "Yorumlar" }).getByRole("listitem")).toHaveCount(6);
    await expect(box(page)).toHaveCount(0);
    await expect(page.getByText("Değerlendirme Özeti")).toHaveCount(0);
    expect(errors).toEqual([]);
});

test("özet varsa: başlık, alt yazı, '52 yoruma göre, 28 Kasım 2026' (İstanbul saati), düz metin; listeden önce", async ({ page }) => {
    const { errors } = await openProduct(page, (state) => {
        state.reviews.aiSummaries[1] = summary("Müşteriler ürünü taze ve lezzetli buluyor.");
    });
    await expect(box(page)).toBeVisible();
    await expect(box(page).getByRole("heading", { name: "Değerlendirme Özeti" })).toBeVisible();
    await expect(box(page)).toContainText("Yapay zekâ ile müşteri yorumlarından oluşturuldu");
    await expect(box(page)).toContainText("52 yoruma göre, 28 Kasım 2026");
    await expect(box(page)).toContainText("Müşteriler ürünü taze ve lezzetli buluyor.");
    // Kısa metinde "Devamını oku" yok.
    await expect(box(page).getByRole("button")).toHaveCount(0);
    // Kutu Değerlendirmeler bölümünün içinde ve yorum listesinden önce.
    await expect(section(page).getByRole("region", { name: "Değerlendirme Özeti" })).toBeVisible();
    const order = await section(page).evaluate((root) => {
        const summaryBox = root.querySelector(".ai-summary");
        const list = root.querySelector(".review-list");
        return Boolean(summaryBox && list && summaryBox.compareDocumentPosition(list) & Node.DOCUMENT_POSITION_FOLLOWING);
    });
    expect(order).toBe(true);
    expect(errors).toEqual([]);
});

test("yayındaki metinli yorum 5'ten azsa kutu gösterilmez (sunucu özet gönderse bile)", async ({ page }) => {
    await openProduct(page, (state) => {
        state.reviews.reviews = textReviews(4);
        state.reviews.aiSummaries[1] = summary("Eski özet.");
    });
    await expect(section(page)).toContainText("4 Değerlendirme");
    await expect(box(page)).toHaveCount(0);
});

test("uzun özet: 'Devamını oku' ile açılır, 'Daha az göster' ile kapanır", async ({ page }) => {
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(LONG); });
    const more = box(page).getByRole("button", { name: "Devamını oku" });
    await expect(more).toBeVisible();
    await expect(more).toHaveAttribute("aria-expanded", "false");
    await expect(box(page)).not.toContainText("SON-CÜMLE.");

    await more.click();
    const less = box(page).getByRole("button", { name: "Daha az göster" });
    await expect(less).toHaveAttribute("aria-expanded", "true");
    await expect(box(page)).toContainText(LONG);

    await less.click();
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toBeVisible();
    await expect(box(page)).not.toContainText("SON-CÜMLE.");
});

test("XSS: özet metnindeki HTML/script düz metin olarak görünür, çalışmaz", async ({ page }) => {
    const payload = `<img src=x onerror="window.__xss=1"><script>window.__xss=2</script><b>kalın</b> **yıldız**`;
    const { errors } = await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(payload); });
    await expect(box(page)).toContainText(payload);
    await expect(box(page).locator("img, script, b, strong")).toHaveCount(0);
    expect(await page.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined();
    expect(errors).toEqual([]);
});

test("özet yüklenemezse kutu yok, ürün sayfasının geri kalanı çalışır", async ({ page }) => {
    await openProduct(page, (state) => {
        state.reviews.aiSummaries[1] = summary("Görünmemeli.");
        state.reviews.planned.push({ key: "GET /api/products/1/reviews/summary", answer: { status: 500, body: { status: 500, code: "X", message: "x" } } });
        state.reviews.planned.push({ key: "GET /api/products/1/reviews/summary", answer: { status: 500, body: { status: 500, code: "X", message: "x" } } });
    });
    await expect(section(page).getByRole("alert")).toBeVisible();
    await expect(box(page)).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Hemen al" })).toBeEnabled();
    await expect(page.getByRole("tab", { name: "Ürün Açıklaması" })).toBeVisible();
});

test("375 px: uzun ve bölünmez özette yatay kaydırma yok, 'Devamını oku' en az 44 px", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(`${"x".repeat(400)} ${LONG}`); });
    const more = box(page).getByRole("button", { name: "Devamını oku" });
    await expect(more).toBeVisible();
    const size = await more.boundingBox();
    expect(size!.height).toBeGreaterThanOrEqual(44);
    expect(size!.width).toBeGreaterThanOrEqual(44);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
    await more.click();
    await expect(box(page).getByRole("button", { name: "Daha az göster" })).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
});

// ---- Ürün kartı puanı (63) ----

const rated = (state: MockState) => {
    state.products = [
        { ...product(1, "Elma", 10), averageRating: 4.8, ratingCount: 166, categoryIds: [10] },
        { ...product(2, "Armut", 15), averageRating: null, ratingCount: 0, categoryIds: [10] },
        { ...product(3, "Ayva", 20), averageRating: 4, ratingCount: 1, categoryIds: [10] },
    ];
};

test("ana sayfa ve arama sonuçları: kartta '4,8 ★ (166)', yorumsuz üründe puan yok", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState();
    rated(state);
    await mockBackend(page, state);
    await page.goto("/home");

    await expect(card(page, "Elma")).toContainText("4,8 ★ (166)");
    await expect(card(page, "Ayva")).toContainText("4,0 ★ (1)");
    await expect(card(page, "Armut")).toBeVisible();
    await expect(card(page, "Armut")).not.toContainText("★");

    await page.getByPlaceholder("Aradığınız ürünü yazın...").fill("el");
    await expect(card(page, "Elma")).toContainText("4,8 ★ (166)");
    await expect(card(page, "Armut")).not.toContainText("★");
    expect(errors).toEqual([]);
});

test("'Benzer ürünler' kartlarında da puan görünür", async ({ page }) => {
    const state = newState();
    rated(state);
    await mockBackend(page, state);
    // mockBackend'den sonra kaydedilir: Playwright'ta son eklenen rota önce çalışır.
    await page.route("**/api/user/categories", (route) => route.fulfill({
        status: 200, contentType: "application/json", body: JSON.stringify([{ id: 10, name: "Meyve", parentIds: [] }]),
    }));
    await page.goto("/product/2");
    const similar = page.locator("section").filter({ has: page.getByRole("heading", { name: "Benzer ürünler" }) });
    await expect(similar.locator("article.store-product").filter({ hasText: "Elma" })).toContainText("4,8 ★ (166)");
    await expect(similar.locator("article.store-product").filter({ hasText: "Ayva" })).toContainText("4,0 ★ (1)");
});

// ---- Ürün kartındaki ad bağlantısı fareyle tıklanabilir ----

for (const width of [1280, 375]) {
    test(`${width} px: fare kartın üstündeyken ürün adına gerçek tıklama ürün sayfasını açar`, async ({ page }) => {
        await page.setViewportSize({ width, height: 900 });
        const state = newState();
        rated(state);
        await mockBackend(page, state);
        await page.goto("/home");

        const name = card(page, "Elma").getByRole("link", { name: "Elma", exact: true });
        await name.scrollIntoViewIfNeeded();
        // Önce fare ada gelir: kartın üzerine gelince açılan eylem alanı (sepet, hemen al) görünür olur.
        const box = (await name.boundingBox())!;
        await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
        await expect(card(page, "Elma").locator(".store-product-actions")).toHaveCSS("opacity", "1");
        // Ad hâlâ en üstteki öğe olmalı (eylem alanı üstüne binmemeli) ve fare tıklaması ürünü açmalı.
        const top = await page.evaluate(({ x, y }) => document.elementFromPoint(x, y)?.closest("a")?.textContent ?? null,
            { x: box.x + box.width / 2, y: box.y + box.height / 2 });
        expect(top).toBe("Elma");
        await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
        await expect(page).toHaveURL(/\/product\/1$/);
        await expect(page.getByRole("heading", { level: 1, name: "Elma" })).toBeVisible();
    });
}

// ---- Kısaltma: emoji ve birleşik işaretler bölünmez (Intl.Segmenter olsa da olmasa da) ----

for (const segmenter of [true, false]) {
    for (const [label, cluster] of [
        ["emoji", "\u{1F600}"],
        ["aile emojisi (ZWJ)", "\u{1F468}\u200D\u{1F469}\u200D\u{1F467}"],
        ["ten renkli emoji", "\u{1F44D}\u{1F3FD}"],
        ["bayrak", "\u{1F1F9}\u{1F1F7}"],
        ["birleşik aksan", "e\u0301"],
    ] as const) {
        test(`kısaltma (Intl.Segmenter ${segmenter ? "var" : "yok"}): sınırdaki ${label} bölünmez`, async ({ page }) => {
            if (!segmenter) await page.addInitScript(() => { delete (Intl as { Segmenter?: unknown }).Segmenter; });
            // Küme 280. kod noktasına denk gelir; tek kod noktalıysa sığar, çok kod noktalıysa tümü dışarıda kalır.
            const fits = [...cluster].length === 1;
            const { errors } = await openProduct(page, (state) => {
                state.reviews.aiSummaries[1] = summary(`${"a".repeat(279)}${cluster}${"b".repeat(30)}`);
            });
            if (!segmenter) expect(await page.evaluate(() => "Segmenter" in Intl)).toBe(false);
            expect(await box(page).locator(".ai-summary-text").textContent()).toBe(`${"a".repeat(279)}${fits ? cluster : ""}…`);
            expect(errors).toEqual([]);
        });
    }
}

test("kısaltma: sınır tam kelime sonuna denk gelirse son kelime atılmaz", async ({ page }) => {
    const head = `${"a".repeat(200)} ${"b".repeat(79)}`;
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(`${head} devam eden metin`); });
    expect(await box(page).locator(".ai-summary-text").textContent()).toBe(`${head}…`);
});

// ---- Eylem alanı: klavye odağında açılır, fare tıklamasından sonra açık kalmaz ----

test("klavye odağı karttayken eylem alanı açık, adın üstüne binmez; odak çıkınca kapanır", async ({ page }) => {
    await mockBackend(page, newState());
    await page.goto("/home");
    const actions = card(page, "Elma").locator(".store-product-actions");
    const name = card(page, "Elma").getByRole("link", { name: "Elma", exact: true });
    await name.focus();
    await page.keyboard.press("Tab");
    await expect(card(page, "Elma").getByRole("button", { name: "Sepete ekle" })).toBeFocused();
    await expect(actions).toHaveCSS("opacity", "1");
    await expect(actions).toHaveCSS("pointer-events", "auto");
    const nameBox = (await name.boundingBox())!;
    await expect.poll(async () => { const a = (await actions.boundingBox())!; return a.y + a.height; }).toBeLessThanOrEqual(nameBox.y);
    await page.keyboard.press("Tab");
    await expect(card(page, "Elma").getByRole("button", { name: "Hemen al" })).toBeFocused();
    await page.keyboard.press("Tab");
    await expect(actions).toHaveCSS("opacity", "0");
});

for (const target of ["Sepete ekle", "+", "favori", "kart"] as const) {
    test(`fareyle tıklama (${target}) sonrası fare karttan çıkınca eylem alanı kapanır`, async ({ page }) => {
        await mockBackend(page, newState());
        await page.goto("/home");
        const elma = card(page, "Elma");
        const actions = elma.locator(".store-product-actions");
        await elma.hover({ position: { x: 20, y: 20 } });
        await expect(actions).toHaveCSS("opacity", "1");
        if (target === "kart") {
            // Basılı tutup dışarıda bırakma: karta odak verir ama ürüne gitmez.
            await page.mouse.down();
        } else if (target === "favori") {
            await elma.locator(".favorite-button").click();
        } else {
            await elma.getByRole("button", { name: "Sepete ekle" }).click();
            if (target === "+") {
                await elma.getByRole("button", { name: "+" }).click();
                await expect(elma.getByRole("button", { name: "+" })).toBeFocused();
            }
        }
        await page.mouse.move(2, 2);
        await page.mouse.up();
        await expect(actions).toHaveCSS("opacity", "0");
    });
}
