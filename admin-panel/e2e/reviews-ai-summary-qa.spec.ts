import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, product, trackConsoleErrors, type MockState } from "./mock-api";
import { storeReview } from "./mock-reviews";
import type { AiSummary } from "../src/types/reviews";
import type { MockAnswer } from "./mock-api";

/**
 * QA (Tester) – P19 kırma testleri: yapay zekâ özet kutusu ve ürün kartı puanı / eylem alanı.
 * Kırmızı olanlar Developer'a geri verilen hataları gösterir.
 */

const box = (page: Page) => page.getByRole("region", { name: "Değerlendirme Özeti" });
const boxText = (page: Page) => box(page).locator(".ai-summary-text");
const card = (page: Page, name: string) => page.locator("article.store-product").filter({ has: page.getByRole("link", { name, exact: true }) });

const summary = (text: string, overrides: Partial<AiSummary> = {}): AiSummary => ({
    text, basedOnReviewCount: 20, generatedAt: "2026-11-27T22:30:00Z", ...overrides,
});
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

/** Kısaltılmış metin (sondaki "…" atılmış) tam metnin grafem sınırında biten bir öneki olmalı. */
async function expectGraphemePrefix(page: Page, full: string) {
    const shown = (await boxText(page).textContent())!;
    expect(shown.endsWith("…")).toBe(true);
    const head = shown.slice(0, -1);
    const result = await page.evaluate(({ full, head }) => {
        const loneSurrogate = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(head);
        const segments = [...new Intl.Segmenter("tr", { granularity: "grapheme" }).segment(full)].map((s) => s.segment);
        let joined = "";
        let onBoundary = head === "";
        for (const segment of segments) {
            joined += segment;
            if (joined === head) { onBoundary = true; break; }
            if (joined.length > head.length) break;
        }
        return { loneSurrogate, onBoundary, isPrefix: full.startsWith(head) };
    }, { full, head });
    expect(result, `kısaltılmış metin: ${JSON.stringify(head.slice(-6))}`).toEqual({ loneSurrogate: false, onBoundary: true, isPrefix: true });
}

// ---------------------------------------------------------------- Kısaltma

test("QA kısaltma: boşluksuz metinde 280. sınırdaki emoji ikiye bölünmez (yarım vekil karakter yok)", async ({ page }) => {
    const full = `${"a".repeat(279)}😀${"b".repeat(30)}`;
    const { errors } = await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(full); });
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toBeVisible();
    await expectGraphemePrefix(page, full);
    expect(errors).toEqual([]);
});

test("QA kısaltma: boşluksuz metinde 280. sınırdaki birleşik aksan (e + U+0301) tabanından ayrılmaz", async ({ page }) => {
    const full = `${"a".repeat(279)}é${"b".repeat(30)}`;
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(full); });
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toBeVisible();
    await expectGraphemePrefix(page, full);
});

test("QA kısaltma: tam 280 karakter (emoji dahil, kod noktası olarak) kısaltılmaz, 'Devamını oku' çıkmaz", async ({ page }) => {
    // 279 harf + 1 emoji = 280 karakter (sunucu da [...text].length / codePoints ile sayar); UTF-16 uzunluğu 281.
    const full = `${"Çok güzel ürün. ".repeat(17)}${"x".repeat(279 - 16 * 17)}😀`;
    expect([...full].length).toBe(280);
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(full); });
    await expect(boxText(page)).toHaveText(full);
    await expect(box(page).getByRole("button")).toHaveCount(0);
});

test("QA kısaltma: tam 280 ASCII karakter kısaltılmaz, 281 kısaltılır", async ({ page }) => {
    const at280 = `${"kelime ".repeat(40)}`.slice(0, 279) + "Z";
    expect(at280.length).toBe(280);
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(at280); });
    await expect(boxText(page)).toHaveText(at280);
    await expect(box(page).getByRole("button")).toHaveCount(0);

    const at281 = `${at280}Q`;
    const state = newState();
    state.reviews.reviews = textReviews(6);
    state.reviews.aiSummaries[1] = summary(at281);
    await page.unrouteAll({ behavior: "ignoreErrors" });
    await mockBackend(page, state);
    await page.reload();
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toBeVisible();
    await expect(boxText(page)).not.toContainText("ZQ");
});

test("QA kısaltma: kelimeleri yalnızca satır sonuyla ayrılmış metin kelime ortasından kesilmez", async ({ page }) => {
    // Madde madde özet: her satır tek kelime, satırlar "\n" ile ayrılmış (boşluk yok).
    const words = Array.from({ length: 60 }, (_, index) => `madde${index}uzunkelime`);
    const full = words.join("\n");
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(full); });
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toBeVisible();
    const shown = (await boxText(page).textContent())!.slice(0, -1);
    const lastLine = shown.split("\n").at(-1)!;
    expect(words, `son satır yarım kelime: ${lastLine}`).toContain(lastLine);
});

test("QA erişilebilirlik: 'Devamını oku' klavyeyle açılıp kapanır, aria-controls metni gösterir, odak düğmede kalır", async ({ page }) => {
    const full = `${"Müşteriler ürünün tazeliğinden memnun. ".repeat(10)}SON.`;
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(full); });
    const more = box(page).getByRole("button", { name: "Devamını oku" });
    const controls = await more.getAttribute("aria-controls");
    expect(controls).toBeTruthy();
    const target = page.locator(`[id="${controls}"]`);
    await expect(target).toHaveCount(1);
    await expect(target).toHaveClass(/ai-summary-text/);

    await more.focus();
    await page.keyboard.press("Enter");
    const less = box(page).getByRole("button", { name: "Daha az göster" });
    await expect(less).toHaveAttribute("aria-expanded", "true");
    await expect(less).toBeFocused();
    await expect(target).toHaveText(full);
    await page.keyboard.press("Space");
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toHaveAttribute("aria-expanded", "false");
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toBeFocused();
});

// ---------------------------------------------------------------- Tuhaf aiSummary değerleri

for (const [label, text] of [["boş", ""], ["yalnızca boşluk", "   \n  "]] as const) {
    test(`QA değer: ${label} özet metni gelirse içi boş kutu gösterilmez`, async ({ page }) => {
        await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary(text); });
        await expect(page.getByRole("region", { name: "Değerlendirmeler" })).toContainText("6 Değerlendirme");
        await expect(box(page)).toHaveCount(0);
    });
}

for (const [label, generatedAt] of [["geçersiz", "dun-gece"], ["eksik (null)", null]] as const) {
    test(`QA değer: ${label} generatedAt ekranda 'Invalid Date' / 1970 olarak çıkmaz, sayfa çökmez`, async ({ page }) => {
        const { errors } = await openProduct(page, (state) => {
            state.reviews.aiSummaries[1] = summary("Kısa özet.", { generatedAt: generatedAt as unknown as string });
        });
        await expect(box(page)).toContainText("Kısa özet.");
        await expect(box(page)).toContainText("20 yoruma göre");
        await expect(box(page)).not.toContainText("Invalid Date");
        await expect(box(page)).not.toContainText("1970");
        expect(errors).toEqual([]);
    });
}

test("QA değer: basedOnReviewCount 1 → '1 yoruma göre' (Türkçede sayıdan sonra tekil)", async ({ page }) => {
    await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary("Tek.", { basedOnReviewCount: 1 }); });
    await expect(box(page)).toContainText("1 yoruma göre, 28 Kasım 2026");
});

test.describe("QA tarih: tarayıcı saat dilimi UTC iken de İstanbul gece yarısı sınırı doğru", () => {
    test.use({ timezoneId: "UTC" });
    for (const [iso, expected] of [
        ["2026-11-27T20:59:59Z", "27 Kasım 2026"],
        ["2026-11-27T21:00:00Z", "28 Kasım 2026"],
        ["2026-12-31T21:00:00Z", "1 Ocak 2027"],
    ] as const) {
        test(`${iso} → ${expected}`, async ({ page }) => {
            await openProduct(page, (state) => { state.reviews.aiSummaries[1] = summary("Özet.", { generatedAt: iso }); });
            await expect(box(page)).toContainText(`20 yoruma göre, ${expected}`);
        });
    }
});

test("QA 375 px: emoji ve satır sonlu uzun özet yatay kaydırma yaratmaz", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await openProduct(page, (state) => {
        state.reviews.aiSummaries[1] = summary(`${"😀".repeat(200)}\n${"ş".repeat(300)}\nhttps://ornek.example/${"a".repeat(200)}`);
    });
    await expect(box(page)).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
    await box(page).getByRole("button", { name: "Devamını oku" }).click();
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
});

// ---------------------------------------------------------------- Ürün değişimi

test("QA ürün değişimi: 'Benzer ürünler' ile geçişte eski ürünün özeti (açık hâli dahil) hiç görünmez", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState();
    state.products = [
        { ...product(1, "Elma", 10), categoryIds: [10] },
        { ...product(2, "Armut", 15), categoryIds: [10] },
    ];
    state.reviews.reviews = textReviews(6);
    const longA = `${"ELMA-ÖZETİ uzun metin. ".repeat(20)}`;
    const longB = `${"ARMUT-ÖZETİ uzun metin. ".repeat(20)}ARMUT-SON`;
    state.reviews.aiSummaries[1] = summary(longA);
    state.reviews.aiSummaries[2] = summary(longB);
    let release!: (answer: MockAnswer) => void;
    await mockBackend(page, state);
    await page.route("**/api/user/categories", (route) => route.fulfill({
        status: 200, contentType: "application/json", body: JSON.stringify([{ id: 10, name: "Meyve", parentIds: [] }]),
    }));
    await page.goto("/product/1");
    await box(page).getByRole("button", { name: "Devamını oku" }).click();
    await expect(box(page).getByRole("button", { name: "Daha az göster" })).toBeVisible();

    // Armut'un özet cevabı test bırakana kadar bekler.
    state.reviews.planned.push({ key: "GET /api/products/2/reviews/summary", answer: { gate: new Promise<MockAnswer>((resolve) => { release = resolve; }) } });
    const similar = page.locator("section").filter({ has: page.getByRole("heading", { name: "Benzer ürünler" }) });
    await similar.getByRole("link", { name: "Armut", exact: true }).click();
    await expect(page.getByRole("heading", { level: 1, name: "Armut" })).toBeVisible();
    await expect(page.getByText("ELMA-ÖZETİ")).toHaveCount(0);
    await expect(box(page)).toHaveCount(0);

    release({
        status: 200,
        body: {
            ratingCount: 6, textCount: 6, averageRating: 5, distribution: { 1: 0, 2: 0, 3: 0, 4: 0, 5: 6 },
            aiSummary: summary(longB),
        },
    });
    await expect(box(page)).toBeVisible();
    // Yeni ürünün kutusu kapalı başlar (Elma'daki "açık" durumu taşınmaz).
    await expect(box(page).getByRole("button", { name: "Devamını oku" })).toHaveAttribute("aria-expanded", "false");
    await expect(box(page)).not.toContainText("ARMUT-SON");
    await expect(page.getByText("ELMA-ÖZETİ")).toHaveCount(0);
    expect(errors).toEqual([]);
});

// ---------------------------------------------------------------- Kart puanı

test("QA kart puanı: ondalık, sınır ve tuhaf değerler", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState();
    state.products = [
        { ...product(1, "Bir", 10), averageRating: 4.75, ratingCount: 4 },
        { ...product(2, "Iki", 10), averageRating: 5, ratingCount: 2 },
        { ...product(3, "Uc", 10), averageRating: null, ratingCount: 7 },
        { ...product(4, "Dort", 10), averageRating: 1, ratingCount: 1 },
        { ...product(5, "Bes", 10), averageRating: 3.95, ratingCount: 1234567 },
        { ...product(6, "Alti", 10) },
        { ...product(7, "Yedi", 10), averageRating: 4.2, ratingCount: 0 },
    ];
    await mockBackend(page, state);
    await page.goto("/home");
    const rating = (name: string) => card(page, name).locator(".store-product-rating");
    await expect(rating("Bir")).toHaveText("4,8 ★ (4)");
    await expect(rating("Iki")).toHaveText("5,0 ★ (2)");
    await expect(rating("Uc")).toHaveCount(0);
    await expect(rating("Dort")).toHaveText("1,0 ★ (1)");
    await expect(rating("Bes")).toContainText("4,0 ★");
    await expect(rating("Alti")).toHaveCount(0);
    await expect(rating("Yedi")).toHaveCount(0);
    await expect(card(page, "Yedi")).not.toContainText(/^0$|\b0\b ★/);
    expect(errors).toEqual([]);
});

test("QA XSS: kartta ürün adı ve puan alanlarındaki HTML düz metin kalır", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState();
    const evil = `<img src=x onerror="window.__xss=1">Zehir`;
    state.products = [{
        ...product(1, evil, 10),
        averageRating: `<img src=x onerror="window.__xss=2">` as unknown as number,
        ratingCount: `<script>window.__xss=3</script>` as unknown as number,
    }];
    await mockBackend(page, state);
    await page.goto("/home");
    await expect(page.getByRole("link", { name: evil, exact: true })).toBeVisible();
    await expect(page.locator("article.store-product img, article.store-product script")).toHaveCount(0);
    expect(await page.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined();
    expect(errors.filter((line) => !line.includes("toLocaleString"))).toEqual([]);
});

test("QA kart puanı: Favoriler sayfasındaki kartta da puan görünür", async ({ page }) => {
    const state = newState();
    state.products = [{ ...product(1, "Elma", 10), averageRating: 4.8, ratingCount: 166 }];
    await mockBackend(page, state);
    await page.goto("/home");
    await card(page, "Elma").locator(".favorite-button").click();
    await page.goto("/favorites");
    await expect(card(page, "Elma")).toContainText("4,8 ★ (166)");
});

// ---------------------------------------------------------------- Kart eylem alanı (hover)

async function hoverCard(page: Page, name: string) {
    const target = card(page, name);
    await target.scrollIntoViewIfNeeded();
    // locator.hover() kullanılmaz: görselin ortasına eylem alanı açıldığı için Playwright "araya giren öğe" diye bekler.
    const image = (await target.locator(".store-product-image").boundingBox())!;
    await page.mouse.move(image.x + 20, image.y + 20);
    await expect(target.locator(".store-product-actions")).toHaveCSS("opacity", "1");
    // Geçiş (transform .15s) bitsin.
    await page.waitForTimeout(250);
    return target;
}

for (const width of [1280, 820, 375]) {
    for (const inCart of [false, true]) {
        test(`QA eylem alanı ${width} px${inCart ? " (ürün sepette, adet seçici)" : ""}: görselin içinde kalır, favori/ad/fiyat üstüne binmez, düğmeler tıklanabilir`, async ({ page }) => {
            await page.setViewportSize({ width, height: 900 });
            const state = newState();
            state.products = [
                { ...product(1, "Elma", 10), averageRating: 4.8, ratingCount: 166 },
                { ...product(2, `Çok uzun ürün adı ${"kelime ".repeat(20)}son`, 15), brandName: "Marka", averageRating: 3.5, ratingCount: 2 },
            ];
            if (inCart) state.cart = [{ productId: 1, quantity: 2 }, { productId: 2, quantity: 1 }];
            await mockBackend(page, state);
            await page.goto("/home");
            if (inCart) await expect(card(page, "Elma").locator(".qty-stepper")).toHaveCount(1);

            for (const name of ["Elma", state.products[1]!.name]) {
                const target = await hoverCard(page, name);
                const geometry = await target.evaluate((root) => {
                    const rect = (selector: string) => root.querySelector(selector)!.getBoundingClientRect();
                    const actions = rect(".store-product-actions");
                    const image = rect(".store-product-image");
                    const favorite = rect(".favorite-button");
                    const title = rect(".store-product-title");
                    const bottom = rect(".store-product-bottom");
                    const hit = [...root.querySelectorAll(".store-product-actions button")].map((button) => {
                        const r = button.getBoundingClientRect();
                        const points = [[r.left + 4, r.top + 4], [r.right - 4, r.top + 4], [r.left + r.width / 2, r.top + r.height / 2], [r.right - 4, r.bottom - 4]];
                        return points.every(([x, y]) => document.elementFromPoint(x!, y!) === button);
                    });
                    const overlaps = (a: DOMRect, b: DOMRect) => a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom;
                    return {
                        insideImage: actions.top >= image.top - 0.5 && actions.bottom <= image.bottom + 0.5,
                        coversFavorite: overlaps(actions, favorite),
                        coversTitle: overlaps(actions, title),
                        coversBottom: overlaps(actions, bottom),
                        buttonsOnTop: hit,
                    };
                });
                expect(geometry.insideImage, `${name}: eylem alanı görselin dışına taşıyor`).toBe(true);
                expect(geometry.coversFavorite, `${name}: eylem alanı favori düğmesinin üstüne biniyor`).toBe(false);
                expect(geometry.coversTitle).toBe(false);
                expect(geometry.coversBottom).toBe(false);
                expect(geometry.buttonsOnTop.every(Boolean), `${name}: düğmelerden biri başka öğenin altında: ${geometry.buttonsOnTop}`).toBe(true);
            }
            expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
        });
    }
}

test("QA eylem alanı: 'Sepete ekle' ve 'Hemen al' tıklanınca kart ürün sayfasına gitmez; Hemen al ödemeye gider", async ({ page }) => {
    const state = newState();
    await mockBackend(page, state);
    await page.goto("/home");
    let target = await hoverCard(page, "Elma");
    await target.getByRole("button", { name: "Sepete ekle" }).click();
    await expect(target.locator(".qty-stepper span")).toHaveText("1");
    await expect(page).toHaveURL(/\/home$/);
    await target.locator(".qty-stepper button").first().click();
    await expect(page).toHaveURL(/\/home$/);

    target = await hoverCard(page, "Armut");
    await target.getByRole("button", { name: "Hemen al" }).click();
    await expect(page).toHaveURL(/\/checkout$/);
});

test("QA eylem alanı: fare ayrılınca alan kapanır ve eski yerindeki düğme artık en üstteki öğe değildir", async ({ page }) => {
    const state = newState();
    await mockBackend(page, state);
    await page.goto("/home");
    const target = await hoverCard(page, "Elma");
    const buy = (await target.getByRole("button", { name: "Hemen al" }).boundingBox())!;
    await page.mouse.move(5, 5);
    await expect(target.locator(".store-product-actions")).toHaveCSS("opacity", "0");
    await expect(target.locator(".store-product-actions")).toHaveCSS("pointer-events", "none");
    const top = await page.evaluate(({ x, y }) => document.elementFromPoint(x, y)?.className ?? "", { x: buy.x + buy.width / 2, y: buy.y + buy.height / 2 });
    expect(top).not.toContain("button");
    expect(state.cart).toEqual([]);
});

test("QA tükenen ürün: eylem alanında 'Tükendi' ve 'Hemen al' pasif; tıklamak sepete eklemez, ödemeye gitmez", async ({ page }) => {
    const state = newState();
    state.products = [product(1, "Elma", 10, 0), product(2, "Armut", 15)];
    await mockBackend(page, state);
    await page.goto("/home");
    const target = await hoverCard(page, "Elma");
    await expect(target.getByRole("button", { name: "Tükendi" })).toBeDisabled();
    await expect(target.getByRole("button", { name: "Hemen al" })).toBeDisabled();
    await expect(target.locator(".store-stock")).toHaveText("Tükendi");
    await target.getByRole("button", { name: "Hemen al" }).click({ force: true });
    await expect(page).not.toHaveURL(/\/checkout/);
    expect(state.cart).toEqual([]);
});

test.describe("QA misafir", () => {
    for (const label of ["Sepete ekle", "Hemen al"]) {
        test(`misafir kart eylem alanında '${label}' → giriş sayfası (?next=), sepete bir şey eklenmez, token'lı istek yok`, async ({ page }) => {
            const state = newState({ guest: true });
            await mockBackend(page, state);
            await page.goto("/home");
            const target = await hoverCard(page, "Elma");
            await target.getByRole("button", { name: label }).click();
            await expect(page).toHaveURL(/\/login\?next=/);
            expect(await page.evaluate(() => Object.keys(localStorage).filter((key) => /cart/i.test(key)).map((key) => localStorage.getItem(key))))
                .not.toContainEqual(expect.stringContaining("\"id\":1"));
            expect(state.cart).toEqual([]);
            expect(state.guestRequestsWithToken).toEqual([]);
        });
    }
});

// ---------------------------------------------------------------- Kartın göründüğü diğer yerler, uzun ad, klavye

test("QA kart puanı: Sepetim sayfasındaki favori kartında da puan görünür", async ({ page }) => {
    const state = newState();
    state.products = [{ ...product(1, "Elma", 10), averageRating: 4.8, ratingCount: 166 }];
    await mockBackend(page, state);
    await page.goto("/home");
    await card(page, "Elma").locator(".favorite-button").click();
    await page.goto("/cart");
    await expect(card(page, "Elma").locator(".store-product-rating")).toHaveText("4,8 ★ (166)");
});

test("QA kart puanı: kategori seçili listede de puan görünür", async ({ page }) => {
    const state = newState();
    state.products = [{ ...product(1, "Elma", 10), averageRating: 4.8, ratingCount: 166, categoryIds: [10] }];
    await mockBackend(page, state);
    await page.route("**/api/user/categories", (route) => route.fulfill({
        status: 200, contentType: "application/json", body: JSON.stringify([{ id: 10, name: "Meyve", parentIds: [] }]),
    }));
    const searched = page.waitForRequest((request) => request.url().includes("categoryIds=10"));
    await page.goto("/home");
    await page.getByRole("button", { name: "▦ Kategoriler" }).click();
    await page.getByText("Meyve", { exact: true }).first().click();
    await page.getByRole("button", { name: "Seçimi uygula" }).click();
    await searched;
    await expect(card(page, "Elma").locator(".store-product-rating")).toHaveText("4,8 ★ (166)");
});

for (const width of [1280, 820, 375]) {
    test(`QA kart ${width} px: boşluksuz çok uzun ad sayfayı yatay kaydırmaz, puan ve fiyat kartın içinde kalır`, async ({ page }) => {
        await page.setViewportSize({ width, height: 900 });
        const state = newState();
        state.products = [{ ...product(1, "Ü".repeat(200), 1234567.89), averageRating: 4.8, ratingCount: 1234567 }];
        await mockBackend(page, state);
        await page.goto("/home");
        await expect(page.locator("article.store-product")).toHaveCount(1);
        expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
        const inside = await page.locator("article.store-product").evaluate((root) => {
            const outer = root.getBoundingClientRect();
            return [".store-product-rating", ".store-product-bottom"].map((selector) => {
                const r = root.querySelector(selector)!.getBoundingClientRect();
                return r.left >= outer.left && r.right <= outer.right + 0.5 && r.bottom <= outer.bottom + 0.5;
            });
        });
        expect(inside).toEqual([true, true]);
    });
}

test("QA klavye: Tab ile 'Sepete ekle' düğmesine gelince eylem alanı görünür olur (odak görünmez düğmede kalmaz)", async ({ page }) => {
    await mockBackend(page, newState());
    await page.goto("/home");
    const link = card(page, "Elma").getByRole("link", { name: "Elma", exact: true });
    await link.focus();
    await page.keyboard.press("Tab");
    await expect(card(page, "Elma").getByRole("button", { name: "Sepete ekle" })).toBeFocused();
    await expect(card(page, "Elma").locator(".store-product-actions")).toHaveCSS("opacity", "1");
});
